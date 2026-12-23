// Windows / Linux 原生窗口外壳：系统 WebView（WebView2 / WebKitGTK）。
use crate::*;
use serde_json::{Value as V, json};
use std::collections::HashMap;
use tao::{
    dpi::LogicalSize,
    event::{Event, WindowEvent},
    event_loop::{ControlFlow, EventLoopBuilder, EventLoopProxy, EventLoopWindowTarget},
    window::{Window, WindowBuilder, WindowId},
};
use unicode_normalization::UnicodeNormalization;
use wry::{DragDropEvent, NewWindowResponse, PageLoadEvent, Rect, WebView, WebViewBuilder};

const SITES: &str = include_str!("../sites.json");

enum UserEvent {
    Bridge {
        id: u64,
        action: String,
        key: String,
    },
    Dropped {
        paths: Vec<PathBuf>,
    },
    Toolbar {
        key: String,
        action: String,
    },
    AccountNav {
        key: String,
        url: String,
    },
    AccountLoad {
        key: String,
        url: String,
        finished: bool,
    },
}

struct Account {
    window: Window,
    toolbar: WebView,
    page: WebView,
    scan: bool,
    url: String,
}

struct AppState {
    root: String,
    sites: V,
    proxy: EventLoopProxy<UserEvent>,
    main_id: WindowId,
    main_window: Window,
    main: WebView,
    local: server::LocalFiles,
    file_keys: HashMap<String, PathBuf>,
    accounts: HashMap<String, Account>,
    contexts: HashMap<String, &'static mut wry::WebContext>,
}

pub fn run(url: String, local: server::LocalFiles) -> Result<()> {
    #[cfg(windows)]
    {
        #[link(name = "kernel32")]
        unsafe extern "system" {
            fn CreateMutexW(
                attrs: *mut std::ffi::c_void,
                owner: i32,
                name: *const u16,
            ) -> *mut std::ffi::c_void;
            fn GetLastError() -> u32;
        }
        let name: Vec<u16> = "Local\\MusicDockSingleInstance\0".encode_utf16().collect();
        let handle = unsafe { CreateMutexW(std::ptr::null_mut(), 0, name.as_ptr()) };
        if !handle.is_null() && unsafe { GetLastError() } == 183 {
            return Ok(());
        }
        // 句柄故意不关闭，随进程退出由系统回收，保持单实例锁。
    }
    #[cfg(windows)]
    unsafe {
        use windows::Win32::System::Com::{COINIT_APARTMENTTHREADED, CoInitializeEx};
        let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
    }
    let root = url.clone();
    let sites: V = serde_json::from_str(SITES)?;
    let event_loop = EventLoopBuilder::<UserEvent>::with_user_event().build();
    let proxy = event_loop.create_proxy();
    let window = WindowBuilder::new()
        .with_title("拾音")
        .with_inner_size(LogicalSize::new(1280.0, 820.0))
        .with_min_inner_size(LogicalSize::new(800.0, 585.0))
        .build(&event_loop)?;
    let main_id = window.id();
    let data_base = db::expand(&std::env::var("SHIYIN_HOME").unwrap_or("~/.shiyin".into()));
    let main_dir = data_base.join("webview").join("main");
    let _ = fs::create_dir_all(&main_dir);
    let main_ctx: &'static mut wry::WebContext =
        Box::leak(Box::new(wry::WebContext::new(Some(main_dir))));
    let main = build_main(&window, &root, &proxy, main_ctx)?;
    let state = AppState {
        root,
        sites,
        proxy,
        main_id,
        main_window: window,
        main,
        local,
        file_keys: HashMap::new(),
        accounts: HashMap::new(),
        contexts: HashMap::new(),
    };
    let mut state = Some(state);
    event_loop.run(move |event, target, control_flow| {
        let Some(st) = state.as_mut() else {
            *control_flow = ControlFlow::Exit;
            return;
        };
        *control_flow = ControlFlow::Wait;
        match event {
            Event::WindowEvent {
                window_id,
                event: WindowEvent::CloseRequested,
                ..
            } => {
                if window_id == st.main_id {
                    *control_flow = ControlFlow::Exit;
                } else if let Some(key) = st
                    .accounts
                    .iter()
                    .find(|(_, account)| account.window.id() == window_id)
                    .map(|(key, _)| key.clone())
                {
                    st.accounts.remove(&key);
                }
            }
            Event::WindowEvent {
                window_id,
                event: WindowEvent::Resized(size),
                ..
            } => {
                if let Some(account) = st.accounts.values().find(|a| a.window.id() == window_id) {
                    let scale = account.window.scale_factor();
                    let logical = size.to_logical::<f64>(scale);
                    let _ = account
                        .toolbar
                        .set_bounds(rect(0.0, 0.0, logical.width, 56.0));
                    let _ = account.page.set_bounds(rect(
                        0.0,
                        56.0,
                        logical.width,
                        (logical.height - 56.0).max(1.0),
                    ));
                }
            }
            Event::UserEvent(event) => match event {
                UserEvent::Bridge { id, action, key } => st.bridge(target, id, &action, &key),
                UserEvent::Dropped { paths } => st.open_paths(paths),
                UserEvent::Toolbar { key, action } => st.toolbar(&key, &action),
                UserEvent::AccountNav { key, url } => {
                    if let Some(account) = st.accounts.get_mut(&key) {
                        account.url = url;
                    }
                    st.update_toolbar(&key);
                }
                UserEvent::AccountLoad { key, url, finished } => {
                    if let Some(account) = st.accounts.get_mut(&key) {
                        account.url = url;
                    }
                    st.update_toolbar(&key);
                    if finished {
                        let site = st.sites.get(&key).cloned();
                        let should_scan = st
                            .accounts
                            .get(&key)
                            .map(|a| {
                                a.scan
                                    && site
                                        .as_ref()
                                        .map(|site_val| {
                                            host_of(s(&site_val["url"])) == host_of(&a.url)
                                        })
                                        .unwrap_or(false)
                            })
                            .unwrap_or(false);
                        if should_scan
                            && let (Some(site), Some(account)) = (site, st.accounts.get_mut(&key))
                        {
                            account.scan = false;
                            let script = scan_script(&site);
                            let _ = account.page.evaluate_script(&script);
                        }
                    }
                }
            },
            Event::LoopDestroyed => {
                // 主窗口退出时一并结束本地服务与所有账户窗口。
                state = None;
            }
            _ => {}
        }
    });
    #[allow(unreachable_code)]
    Ok(())
}

fn debug_log(message: &str) {
    if std::env::var_os("MUSICDOCK_DEBUG_LOG").is_none() {
        return;
    }
    let base = db::expand(&std::env::var("SHIYIN_HOME").unwrap_or("~/.shiyin".into()));
    let _ = fs::create_dir_all(&base);
    if let Ok(mut file) = fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(base.join("shell.log"))
    {
        let _ = writeln!(file, "{message}");
    }
}

fn rect(x: f64, y: f64, width: f64, height: f64) -> Rect {
    Rect {
        position: wry::dpi::LogicalPosition::new(x, y).into(),
        size: wry::dpi::LogicalSize::new(width, height).into(),
    }
}

fn bridge_js() -> &'static str {
    r#"(() => {
  const pending = new Map(); let seq = 0; const listeners = [];
  window.__dockResolve = (id, ok, value, error) => {
    const p = pending.get(id); if (!p) return; pending.delete(id);
    if (ok) p.resolve(value); else p.reject(new Error(error || "操作失败"));
  };
  const call = (action, payload) => new Promise((resolve, reject) => {
    const id = ++seq; pending.set(id, {resolve, reject});
    window.ipc.postMessage(JSON.stringify(Object.assign({id, action}, payload || {})));
  });
  window.addEventListener("mdPlaylist", e => listeners.forEach(fn => { try { fn(e.detail); } catch (_) {} }));
  window.musicDock = Object.freeze({
    mac: false,
    tags: file => call("tags", {key: file.name.normalize("NFC") + ":" + file.size}),
    open: key => call("open", {key}),
    clear: key => call("clear", {key}),
    pickFiles: () => call("pickFiles", {}),
    onPlaylist: fn => listeners.push(fn)
  });
})();"#
}

fn build_main(
    window: &Window,
    root: &str,
    proxy: &EventLoopProxy<UserEvent>,
    ctx: &'static mut wry::WebContext,
) -> Result<WebView> {
    let ipc = proxy.clone();
    let drag = proxy.clone();
    let nav_root = root.to_string();
    let builder = WebViewBuilder::new_with_web_context(ctx)
        .with_url(root)
        .with_autoplay(true)
        .with_initialization_script(bridge_js())
        .with_ipc_handler(move |req: wry::http::Request<String>| {
            if let Ok(v) = serde_json::from_str::<V>(req.body()) {
                let _ = ipc.send_event(UserEvent::Bridge {
                    id: v["id"].as_u64().unwrap_or(0),
                    action: s(&v["action"]).to_string(),
                    key: s(&v["key"]).to_string(),
                });
            }
        })
        .with_drag_drop_handler(move |event| {
            if let DragDropEvent::Drop { paths, .. } = event {
                let _ = drag.send_event(UserEvent::Dropped { paths });
            }
            true
        })
        .with_navigation_handler(move |url| url.starts_with(&nav_root) || url == "about:blank")
        .with_new_window_req_handler(|_, _| NewWindowResponse::Deny)
        .with_permission_handler(|_| wry::PermissionResponse::Deny);
    #[cfg(windows)]
    let builder = {
        use wry::WebViewBuilderExtWindows;
        match std::env::var("MUSICDOCK_DEVTOOLS_PORT") {
            Ok(port) if !port.is_empty() => {
                builder.with_additional_browser_args(format!("--remote-debugging-port={port}"))
            }
            _ => builder,
        }
    };
    #[cfg(windows)]
    {
        builder.build(window).map_err(|e| e.to_string().into())
    }
    #[cfg(target_os = "linux")]
    {
        use tao::platform::unix::WindowExtUnix;
        use wry::WebViewBuilderExtUnix;
        let vbox = window.default_vbox().ok_or("窗口初始化失败")?;
        builder.build_gtk(vbox).map_err(|e| e.to_string().into())
    }
    #[cfg(not(any(windows, target_os = "linux")))]
    {
        let _ = window;
        Err("当前平台不支持原生外壳".into())
    }
}

impl AppState {
    fn resolve(&self, id: u64, result: Result<V>) {
        let script = match result {
            Ok(v) => format!("window.__dockResolve({id}, true, {}, null);", v),
            Err(e) => format!(
                "window.__dockResolve({id}, false, null, {});",
                json!(e.to_string())
            ),
        };
        let _ = self.main.evaluate_script(&script);
    }
    fn bridge(
        &mut self,
        target: &EventLoopWindowTarget<UserEvent>,
        id: u64,
        action: &str,
        key: &str,
    ) {
        match action {
            "tags" => {
                let value = self
                    .file_keys
                    .get(key)
                    .filter(|path| path.is_file() && media::audio_mime(path).is_some())
                    .and_then(|path| media::tags(path).ok())
                    .unwrap_or_else(|| json!({}));
                self.resolve(id, Ok(value));
            }
            "pickFiles" => {
                let paths = pick_files();
                if !paths.is_empty() {
                    self.open_paths(paths);
                }
                self.resolve(id, Ok(json!(true)));
            }
            "open" => {
                if let Some(site) = self.sites.get(key).cloned() {
                    match self.open_account(target, key, &site) {
                        Ok(()) => self.resolve(id, Ok(json!(true))),
                        Err(e) => self.resolve(id, Err(e)),
                    }
                } else {
                    self.resolve(id, Err("未知平台".into()));
                }
            }
            "clear" => {
                if let Some(account) = self.accounts.remove(key) {
                    let _ = account.page.clear_all_browsing_data();
                }
                self.resolve(id, Ok(json!(true)));
            }
            _ => self.resolve(id, Err("未知操作".into())),
        }
    }
    fn open_paths(&mut self, paths: Vec<PathBuf>) {
        let entries = register_files(paths, &self.root, &self.local, &mut self.file_keys);
        debug_log(&format!("open_paths entries={}", V::Array(entries.clone())));
        if entries.is_empty() {
            return;
        }
        let script = format!(
            "window.openNativeFiles && window.openNativeFiles({});",
            V::Array(entries)
        );
        if let Err(error) = self.main.evaluate_script(&script) {
            debug_log(&format!("evaluate openNativeFiles error: {error}"));
        }
    }
    fn open_account(
        &mut self,
        target: &EventLoopWindowTarget<UserEvent>,
        key: &str,
        site: &V,
    ) -> Result<()> {
        if let Some(account) = self.accounts.get_mut(key) {
            account.window.set_focus();
            account.scan = true;
            let _ = account.page.load_url(s(&site["url"]));
            return Ok(());
        }
        let title = format!("{} · 拾音", s(&site["name"]));
        let window = WindowBuilder::new()
            .with_title(&title)
            .with_inner_size(LogicalSize::new(1100.0, 770.0))
            .with_min_inner_size(LogicalSize::new(740.0, 520.0))
            .build(target)?;
        let base = db::expand(&std::env::var("SHIYIN_HOME").unwrap_or("~/.shiyin".into()));
        let data_dir = base.join("webview").join(key);
        let _ = fs::create_dir_all(&data_dir);
        if !self.contexts.contains_key(key) {
            let leaked: &'static mut wry::WebContext =
                Box::leak(Box::new(wry::WebContext::new(Some(data_dir))));
            self.contexts.insert(key.to_string(), leaked);
        }
        let toolbar_proxy = self.proxy.clone();
        let toolbar_key = key.to_string();
        let toolbar_builder = WebViewBuilder::new()
            .with_html(TOOLBAR_HTML)
            .with_ipc_handler(move |req: wry::http::Request<String>| {
                if let Ok(v) = serde_json::from_str::<V>(req.body())
                    && s(&v["action"]) == "toolbar"
                {
                    let _ = toolbar_proxy.send_event(UserEvent::Toolbar {
                        key: toolbar_key.clone(),
                        action: s(&v["button"]).to_string(),
                    });
                }
            });
        let nav_proxy = self.proxy.clone();
        let nav_key = key.to_string();
        let nav_site = site.clone();
        let load_proxy = self.proxy.clone();
        let load_key = key.to_string();
        let site_origin = site.clone();
        let page_url = s(&site["url"]).to_string();
        #[cfg(target_os = "linux")]
        let fixed = {
            use gtk::prelude::*;
            use tao::platform::unix::WindowExtUnix;
            let vbox = window.default_vbox().ok_or("窗口初始化失败")?;
            let fixed = gtk::Fixed::new();
            fixed.show_all();
            vbox.pack_start(&fixed, true, true, 0);
            fixed
        };
        let (toolbar, page) = {
            let ctx: &mut wry::WebContext = &mut **self.contexts.get_mut(key).unwrap();
            let page_builder = WebViewBuilder::new_with_web_context(ctx)
                .with_url(&page_url)
                .with_navigation_handler(move |url| {
                    let allow = nav_allowed(&nav_site, &url);
                    if allow {
                        let _ = nav_proxy.send_event(UserEvent::AccountNav {
                            key: nav_key.clone(),
                            url,
                        });
                    }
                    allow
                })
                .with_new_window_req_handler({
                    let site = site_origin.clone();
                    move |url, _| {
                        if nav_allowed(&site, &url) {
                            NewWindowResponse::Allow
                        } else {
                            NewWindowResponse::Deny
                        }
                    }
                })
                .with_on_page_load_handler(move |event, url| {
                    let _ = load_proxy.send_event(UserEvent::AccountLoad {
                        key: load_key.clone(),
                        url,
                        finished: matches!(event, PageLoadEvent::Finished),
                    });
                })
                .with_permission_handler(|_| wry::PermissionResponse::Deny);
            #[cfg(target_os = "windows")]
            let (toolbar, page) = {
                let toolbar = toolbar_builder
                    .with_bounds(rect(0.0, 0.0, 1100.0, 56.0))
                    .build_as_child(&window)
                    .map_err(|e| e.to_string())?;
                let page = page_builder
                    .with_bounds(rect(0.0, 56.0, 1100.0, 714.0))
                    .build_as_child(&window)
                    .map_err(|e| e.to_string())?;
                (toolbar, page)
            };
            #[cfg(target_os = "linux")]
            let (toolbar, page) = {
                use wry::WebViewBuilderExtUnix;
                let toolbar = toolbar_builder
                    .with_bounds(rect(0.0, 0.0, 1100.0, 56.0))
                    .build_gtk(&fixed)
                    .map_err(|e| e.to_string())?;
                let page = page_builder
                    .with_bounds(rect(0.0, 56.0, 1100.0, 714.0))
                    .build_gtk(&fixed)
                    .map_err(|e| e.to_string())?;
                (toolbar, page)
            };
            (toolbar, page)
        };
        let _ = &window;
        #[cfg(target_os = "linux")]
        let _ = &fixed;
        self.accounts.insert(
            key.to_string(),
            Account {
                window,
                toolbar,
                page,
                scan: true,
                url: page_url,
            },
        );
        self.update_toolbar(key);
        Ok(())
    }
    fn toolbar(&mut self, key: &str, action: &str) {
        let Some(site) = self.sites.get(key).cloned() else {
            return;
        };
        match action {
            "ready" => {}
            "back" => {
                if let Some(account) = self.accounts.get(key) {
                    let _ = account.page.go_back();
                }
            }
            "reload" => {
                if let Some(account) = self.accounts.get(key) {
                    let _ = account.page.reload();
                }
            }
            "home" => {
                if let Some(account) = self.accounts.get_mut(key) {
                    account.scan = false;
                    let _ = account.page.load_url(s(&site["url"]));
                }
            }
            "scan" => {
                if let Some(account) = self.accounts.get_mut(key) {
                    account.scan = true;
                    let _ = account.page.load_url(s(&site["url"]));
                }
            }
            "import" => {
                let url = self
                    .accounts
                    .get(key)
                    .and_then(|account| canonical_playlist_url(key, &account.url));
                if let Some(url) = url {
                    let script = format!(
                        "window.dispatchEvent(new CustomEvent('mdPlaylist', {{detail: {}}}));",
                        json!(url)
                    );
                    let _ = self.main.evaluate_script(&script);
                    self.accounts.remove(key);
                    self.main_window.set_focus();
                }
            }
            "close" => {
                self.accounts.remove(key);
                self.main_window.set_focus();
            }
            _ => {}
        }
        self.update_toolbar(key);
    }
    fn update_toolbar(&self, key: &str) {
        let (Some(account), Some(site)) = (self.accounts.get(key), self.sites.get(key)) else {
            return;
        };
        let tip = if key == "kuwo" {
            "请阅读协议，再选微信或 QQ 扫码".to_string()
        } else if key == "qq" {
            "请用手机 QQ 或微信扫码".to_string()
        } else {
            format!("请用{} App 扫码", s(&site["name"]))
        };
        let status = json!({
            "name": s(&site["name"]),
            "tip": tip,
            "host": host_of(&account.url),
            "canBack": account.page.can_go_back().unwrap_or(false),
            "canImport": canonical_playlist_url(key, &account.url).is_some(),
            "hasPlaylists": matches!(key, "netease" | "qq" | "kuwo"),
            "error": ""
        });
        let script = format!("window.__dockStatus && window.__dockStatus({status});");
        let _ = account.toolbar.evaluate_script(&script);
    }
}

fn register_files(
    paths: Vec<PathBuf>,
    root: &str,
    local: &server::LocalFiles,
    file_keys: &mut HashMap<String, PathBuf>,
) -> Vec<V> {
    let mut lrcs: HashMap<String, PathBuf> = HashMap::new();
    for path in &paths {
        let is_lrc = path
            .extension()
            .and_then(|ext| ext.to_str())
            .map(|ext| ext.eq_ignore_ascii_case("lrc"))
            .unwrap_or(false);
        if is_lrc
            && path.is_file()
            && let Some(stem) = path.file_stem().and_then(|s| s.to_str())
        {
            lrcs.insert(stem.to_lowercase(), path.clone());
        }
    }
    let mut entries = Vec::new();
    for path in paths {
        if !path.is_file() || media::audio_mime(&path).is_none() {
            continue;
        }
        let Some(name) = path
            .file_name()
            .and_then(|n| n.to_str())
            .map(str::to_string)
        else {
            continue;
        };
        let size = path.metadata().map(|m| m.len()).unwrap_or(0);
        let normalized: String = name.nfc().collect();
        file_keys.insert(format!("{normalized}:{size}"), path.clone());
        let id = format!("{:016x}{:016x}", random(), random());
        local.lock().unwrap().insert(id.clone(), path.clone());
        let lrc_url = path
            .file_stem()
            .and_then(|s| s.to_str())
            .and_then(|stem| lrcs.get(&stem.to_lowercase()))
            .map(|lrc| {
                let lid = format!("{:016x}{:016x}", random(), random());
                local.lock().unwrap().insert(lid.clone(), lrc.clone());
                format!("{root}api/local/{lid}")
            });
        entries.push(json!({
            "name": name,
            "size": size,
            "url": format!("{root}api/local/{id}"),
            "lrcUrl": lrc_url
        }));
    }
    entries
}

#[cfg(target_os = "windows")]
fn pick_files() -> Vec<PathBuf> {
    use windows::Win32::System::Com::{CLSCTX_ALL, CoCreateInstance};
    use windows::Win32::UI::Shell::{
        FOS_ALLOWMULTISELECT, FOS_FILEMUSTEXIST, FileOpenDialog, IFileOpenDialog, SIGDN_FILESYSPATH,
    };
    use windows::core::HSTRING;
    let pick = || -> windows::core::Result<Vec<PathBuf>> {
        let dialog: IFileOpenDialog =
            unsafe { CoCreateInstance(&FileOpenDialog, None, CLSCTX_ALL)? };
        unsafe {
            let options = dialog.GetOptions()?;
            dialog.SetOptions(options | FOS_ALLOWMULTISELECT | FOS_FILEMUSTEXIST)?;
            let title = HSTRING::from("选择音频文件");
            dialog.SetTitle(&title)?;
            dialog.Show(None)?;
            let items = dialog.GetResults()?;
            let count = items.GetCount()?;
            let mut out = Vec::new();
            for index in 0..count {
                let item = items.GetItemAt(index)?;
                let name = item.GetDisplayName(SIGDN_FILESYSPATH)?;
                let text = name.to_string()?;
                windows::Win32::System::Com::CoTaskMemFree(Some(name.0 as *const std::ffi::c_void));
                out.push(PathBuf::from(text));
            }
            Ok(out)
        }
    };
    let result = pick();
    match &result {
        Ok(paths) => debug_log(&format!("pick ok: {paths:?}")),
        Err(error) => debug_log(&format!("pick error: {error}")),
    }
    result.unwrap_or_default()
}

#[cfg(target_os = "linux")]
fn pick_files() -> Vec<PathBuf> {
    use gtk::prelude::*;
    let dialog = gtk::FileChooserDialog::with_buttons(
        Some("选择音频文件"),
        None::<&gtk::Window>,
        gtk::FileChooserAction::Open,
        &[
            ("取消", gtk::ResponseType::Cancel),
            ("打开", gtk::ResponseType::Accept),
        ],
    );
    dialog.set_select_multiple(true);
    let filter = gtk::FileFilter::new();
    filter.set_name(Some("音频文件"));
    for pattern in [
        "*.mp3", "*.flac", "*.m4a", "*.wav", "*.ogg", "*.opus", "*.aac", "*.lrc",
    ] {
        filter.add_pattern(pattern);
    }
    dialog.add_filter(filter);
    let files = if dialog.run() == gtk::ResponseType::Accept {
        dialog.filenames()
    } else {
        Vec::new()
    };
    dialog.close();
    files
}

fn host_of(url: &str) -> String {
    let rest = url
        .strip_prefix("https://")
        .or_else(|| url.strip_prefix("http://"))
        .unwrap_or("");
    rest.split(['/', '?', '#'])
        .next()
        .unwrap_or("")
        .rsplit('@')
        .next()
        .unwrap_or("")
        .split(':')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase()
}

fn nav_allowed(site: &V, url: &str) -> bool {
    if url == "about:blank" {
        return true;
    }
    let Some(rest) = url.strip_prefix("https://") else {
        return false;
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    if authority.contains('@') || authority.contains(':') {
        return false;
    }
    let host = authority.to_ascii_lowercase();
    let mut hosts: Vec<String> = site["hosts"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|v| v.as_str().map(|s| s.to_ascii_lowercase()))
        .collect();
    for extra in [
        "open.weixin.qq.com",
        "graph.qq.com",
        "ptlogin2.qq.com",
        "oauth.weibo.com",
    ] {
        hosts.push(extra.to_string());
    }
    hosts
        .iter()
        .any(|domain| host == *domain || host.ends_with(&format!(".{domain}")))
}

fn canonical_playlist_url(key: &str, url: &str) -> Option<String> {
    let (source, id) = sources::detect(url)?;
    if source != key {
        return None;
    }
    let prefix = match source {
        "qq" => "https://y.qq.com/n/ryqq/playlist/",
        "kuwo" => "https://www.kuwo.cn/playlist_detail/",
        _ => "https://music.163.com/playlist?id=",
    };
    Some(format!("{prefix}{id}"))
}

fn scan_script(site: &V) -> String {
    let selector = json!(s(&site["selector"]));
    let home = json!(s(&site["url"]));
    format!(
        r#"(async()=>{{for(let i=0;i<26;i++){{await new Promise(r=>setTimeout(r,i?230:550));if(location.origin!==new URL({home}).origin)return;const a=[...document.querySelectorAll({selector})].find(el=>el.getBoundingClientRect().width && /^登\s*[录陆]$/.test(el.innerText.trim()));if(a){{a.click();return;}}}}}})();"#
    )
}

const TOOLBAR_HTML: &str = r#"<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><title>拾音</title>
<style>
html,body{margin:0;height:100%;background:#121723;color:#e8edf5;font:13px system-ui,"Microsoft YaHei",sans-serif;overflow:hidden}
header{height:56px;box-sizing:border-box;display:flex;align-items:center;gap:10px;padding:0 12px;border-bottom:1px solid #ffffff14}
.status{flex:1;min-width:0;display:flex;gap:8px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.status strong{font-size:14px}.status span{color:#96a3b8;overflow:hidden;text-overflow:ellipsis}
.actions{display:flex;gap:6px;flex-shrink:0}
button{height:32px;padding:0 10px;border-radius:8px;border:1px solid #ffffff1f;background:#ffffff0d;color:#e8edf5;cursor:pointer;font-size:12px}
button:hover:not(:disabled){background:#ffffff19}button:disabled{opacity:.4;cursor:default}
</style></head><body>
<header><div class="status"><strong id="site"></strong><span id="tip"></span></div>
<div class="actions">
<button data-action="back">后退</button><button data-action="reload">刷新</button>
<button data-action="home">首页</button><button data-action="scan">重新扫码</button>
<button data-action="import" id="import">导入当前歌单</button><button data-action="close">回到拾音</button>
</div></header>
<script>
for (const b of document.querySelectorAll("button[data-action]")) b.onclick = () => window.ipc.postMessage(JSON.stringify({action:"toolbar", button:b.dataset.action}));
window.__dockStatus = data => {
  document.getElementById("site").textContent = data.name || "";
  document.getElementById("tip").textContent = data.error || [data.host, data.tip].filter(Boolean).join("  ·  ");
  document.querySelector('[data-action="back"]').disabled = !data.canBack;
  const imp = document.getElementById("import");
  imp.hidden = !data.hasPlaylists; imp.disabled = !data.canImport;
};
window.addEventListener("DOMContentLoaded", () => window.ipc.postMessage(JSON.stringify({action:"toolbar", button:"ready"})));
</script></body></html>"#;

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex};

    #[test]
    fn native_file_registration_pairs_lyrics() {
        let web = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../web");
        let local: server::LocalFiles = Arc::new(Mutex::new(HashMap::new()));
        let mut keys = HashMap::new();
        let entries = register_files(
            vec![web.join("tide.mp3"), web.join("tide.lrc")],
            "http://127.0.0.1:1/prefix/",
            &local,
            &mut keys,
        );
        assert_eq!(entries.len(), 1);
        assert!(
            entries[0]["url"]
                .as_str()
                .unwrap()
                .starts_with("http://127.0.0.1:1/prefix/api/local/")
        );
        assert!(
            entries[0]["lrcUrl"]
                .as_str()
                .unwrap()
                .contains("/api/local/")
        );
        let key = format!("tide.mp3:{}", entries[0]["size"].as_u64().unwrap());
        assert!(keys.contains_key(&key));
        assert_eq!(local.lock().unwrap().len(), 2);
    }

    #[test]
    fn platform_navigation_and_playlist_links() {
        let sites: V = serde_json::from_str(SITES).unwrap();
        assert!(nav_allowed(&sites["netease"], "https://music.163.com/#/my"));
        assert!(!nav_allowed(&sites["netease"], "http://music.163.com/"));
        assert!(!nav_allowed(
            &sites["netease"],
            "https://music.163.com.evil.example/"
        ));
        assert_eq!(
            canonical_playlist_url("netease", "https://music.163.com/#/playlist?id=123"),
            Some("https://music.163.com/playlist?id=123".into())
        );
        assert_eq!(
            canonical_playlist_url("qq", "https://y.qq.com/n/ryqq/playlist/555"),
            Some("https://y.qq.com/n/ryqq/playlist/555".into())
        );
        assert_eq!(
            canonical_playlist_url("netease", "https://music.163.com/"),
            None
        );
    }
}
