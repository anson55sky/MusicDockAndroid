use crate::*;
use net::{decode, param};
use std::io::{self, BufWriter};
use tiny_http::{Header, Request, Response, StatusCode};

pub type LocalFiles = Arc<Mutex<std::collections::HashMap<String, PathBuf>>>;
pub struct State {
    pub db: Arc<Mutex<db::Db>>,
    pub jobs: Arc<Mutex<jobs::Queue>>,
    pub web: PathBuf,
    pub prefix: String,
    pub host: String,
    pub start: Instant,
    pub local: LocalFiles,
}
fn header(k: &str, v: &str) -> Header {
    Header::from_bytes(k, v).unwrap()
}
fn value<'a>(r: &'a Request, k: &'static str) -> &'a str {
    r.headers()
        .iter()
        .find(|h| h.field.equiv(k))
        .map(|h| h.value.as_str())
        .unwrap_or("")
}
fn reply(req: Request, status: u16, body: Vec<u8>, mime: &str) {
    let _ = req.respond(
        Response::from_data(body)
            .with_status_code(status)
            .with_header(header("Content-Type", mime))
            .with_header(header("X-Content-Type-Options", "nosniff"))
            .with_header(header("Cache-Control", "no-store")),
    );
}
fn fail(req: Request, status: u16, msg: &str) {
    reply(
        req,
        status,
        json!({"detail":msg}).to_string().into_bytes(),
        "application/json",
    )
}
fn send_json(req: Request, result: Result<V>) {
    match result {
        Ok(v) => reply(req, 200, v.to_string().into_bytes(), "application/json"),
        Err(e) => fail(req, 400, &e.to_string()),
    }
}
fn range(raw: &str, size: u64) -> Option<(u64, u64)> {
    let (a, b) = raw.strip_prefix("bytes=")?.split_once('-')?;
    let last = size.checked_sub(1)?;
    let start = if a.is_empty() {
        size.saturating_sub(b.parse().ok()?)
    } else {
        a.parse().ok()?
    };
    let end = if b.is_empty() || a.is_empty() {
        last
    } else {
        last.min(b.parse().ok()?)
    };
    (start <= end).then_some((start, end))
}
fn send_file(req: Request, path: &Path, mime: &str) {
    let Ok(mut file) = fs::File::open(path) else {
        return fail(req, 404, "找不到文件");
    };
    let Ok(meta) = file.metadata() else {
        return fail(req, 404, "无法读取文件");
    };
    let size = meta.len();
    let mut headers = vec![
        header("Content-Type", mime),
        header("Accept-Ranges", "bytes"),
        header("Referrer-Policy", "no-referrer"),
        header("Cache-Control", "no-store"),
        header("X-Content-Type-Options", "nosniff"),
    ];
    if mime.starts_with("text/html") {
        headers.push(header("Content-Security-Policy","default-src 'self'; img-src 'self' https: http: data: blob:; media-src 'self' blob:; style-src 'self' 'unsafe-inline'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'"));
    }
    let range_header = value(&req, "Range");
    let (status, length) = if range_header.is_empty() {
        (200, size)
    } else {
        let Some((start, end)) = range(range_header, size) else {
            let _ = req.respond(
                Response::empty(416)
                    .with_header(header("Content-Range", &format!("bytes */{size}"))),
            );
            return;
        };
        if file.seek(io::SeekFrom::Start(start)).is_err() {
            return fail(req, 404, "无法定位文件");
        }
        headers.push(header(
            "Content-Range",
            &format!("bytes {start}-{end}/{size}"),
        ));
        (206, end - start + 1)
    };
    let _ = req.respond(
        Response::new(
            StatusCode(status),
            headers,
            file.take(length),
            Some(length as usize),
            None,
        )
        .with_chunked_threshold(usize::MAX),
    );
}
fn asset(req: Request, web: &Path, name: &str) {
    if name.contains(['/', '\\']) || name.starts_with('.') {
        return fail(req, 404, "无此资源");
    }
    let mime = match name.rsplit('.').next().unwrap_or_default() {
        "html" => "text/html; charset=utf-8",
        "js" => "text/javascript; charset=utf-8",
        "css" => "text/css",
        "mp3" => "audio/mpeg",
        "lrc" => "text/plain; charset=utf-8",
        "svg" => "image/svg+xml",
        _ => return fail(req, 404, "无此资源"),
    };
    send_file(req, &web.join(name), mime)
}
type Writer = BufWriter<Box<dyn Write + Send>>;
fn chunk(out: &mut Writer, data: &[u8]) -> io::Result<()> {
    write!(out, "{:x}\r\n", data.len())?;
    out.write_all(data)?;
    out.write_all(b"\r\n")?;
    out.flush()
}
fn events(req: Request) -> io::Result<Writer> {
    let mut out = BufWriter::new(req.into_writer());
    out.write_all(b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\nTransfer-Encoding: chunked\r\n\r\n")?;
    out.flush()?;
    Ok(out)
}
fn event(out: &mut Writer, msg: &str) -> io::Result<()> {
    chunk(out, format!("data: {msg}\n\n").as_bytes())
}
fn updates(req: Request, queue: &Mutex<jobs::Queue>) -> io::Result<()> {
    let rx = queue.lock().unwrap().subscribe();
    let mut out = events(req)?;
    loop {
        match rx.recv_timeout(Duration::from_secs(15)) {
            Ok(v) => event(&mut out, &v)?,
            Err(mpsc::RecvTimeoutError::Timeout) => chunk(&mut out, b": ping\n\n")?,
            Err(_) => return chunk(&mut out, &[]),
        }
    }
}
fn search(req: Request, st: &State, q: &str, stream: bool) -> Result<()> {
    let keyword = param(q, "q").trim().to_owned();
    if !(1..=100).contains(&keyword.chars().count()) {
        fail(req, 422, "关键词长度应在 1 到 100 之间");
        return Ok(());
    }
    let limit = param(q, "limit")
        .parse::<usize>()
        .unwrap_or(12)
        .clamp(1, 30);
    let keys = param(q, "sources");
    let sources: Vec<V> = serde_json::from_str(sources::SITES)?;
    let mut chosen: Vec<_> = sources
        .iter()
        .filter(|x| keys.split(',').any(|k| k == x["key"]))
        .collect();
    if chosen.is_empty() {
        chosen = sources
            .iter()
            .filter(|x| x["default_enabled"] == true)
            .collect()
    }
    let mut request = Some(req);
    let mut output = if stream {
        let mut w = events(request.take().unwrap())?;
        event(
            &mut w,
            &json!({"type":"start","keyword":keyword,"sources":chosen}).to_string(),
        )?;
        Some(w)
    } else {
        None
    };
    let (tx, rx) = mpsc::channel();
    let mut pending = std::collections::BTreeSet::new();
    let start = Instant::now();
    for item in chosen {
        let key = s(&item["key"]).to_owned();
        pending.insert(key.clone());
        let (tx, word) = (tx.clone(), keyword.clone());
        thread::spawn(move || {
            let result = sources::search(&key, &word, limit);
            let _ = tx.send((key, result));
        });
    }
    drop(tx);
    let mut all = json!({});
    let mut total = 0;
    while !pending.is_empty() {
        let timeout = Duration::from_secs(12).saturating_sub(start.elapsed());
        let (key, result) = rx
            .recv_timeout(timeout)
            .unwrap_or_else(|_| (pending.first().unwrap().clone(), Err("搜索超时".into())));
        if !pending.remove(&key) {
            continue;
        }
        let (tracks, error) = match result {
            Ok(rows) => (st.db.lock().unwrap().remember(rows)?, String::new()),
            Err(e) => (json!([]), e.to_string()),
        };
        let count = sources::list(&tracks).len();
        total += count;
        let v = json!({"type":"result","source":key,"tracks":tracks,"count":count,"error":error,"ms":start.elapsed().as_millis() as u64});
        if let Some(w) = &mut output {
            event(w, &v.to_string())?
        } else {
            all[key] = v
        }
    }
    if let Some(w) = &mut output {
        event(w, &json!({"type":"done","total":total}).to_string())?;
        chunk(w, &[])?
    }
    if let Some(req) = request {
        send_json(
            req,
            Ok(json!({"keyword":keyword,"results":all,"total":total})),
        )
    }
    Ok(())
}
fn preview(req: Request, mut track: sources::Track) {
    let range = value(&req, "Range")
        .strip_prefix("bytes=")
        .unwrap_or("")
        .to_owned();
    if !range.bytes().all(|b| b.is_ascii_digit() || b == b'-') {
        return fail(req, 416, "范围无效");
    }
    // 与手机端一致：先试镜像/无损，再退标准音质；逐个尝试上游直链
    let mut candidates = Vec::new();
    if let Ok(t) = sources::resolve(&mut track, true, true) { candidates.push(t); }
    if let Ok(t) = sources::resolve(&mut track, false, false) { candidates.push(t); }
    if candidates.is_empty() {
        return fail(req, 502, "该曲目没有公开试听地址");
    }
    let mut req = req;
    for target in candidates {
        match try_stream(req, &target, &range) {
            None => return,          // 响应头已写出，流已交给客户端
            Some(original) => req = original, // 上游不可用，换下一个候选
        }
    }
    fail(req, 502, "试听源暂时不可用")
}

/// 返回 None 表示已开始向客户端写响应；返回 Some(req) 表示上游失败、可换候选重试
fn try_stream(req: Request, target: &sources::Target, range: &str) -> Option<Request> {
    let mut request = Some(req);
    let mut output = None;
    let mut chunked = true;
    let result = net::stream(
        &target.url,
        target.referer,
        range,
        &|| false,
        &mut |info, data| {
            if let Some(req) = request.take() {
                let mut w = BufWriter::new(req.into_writer());
                let code = if info.status == 206 { "206 Partial Content" } else { "200 OK" };
                let mime = if info.mime.starts_with("audio/") {
                    &info.mime
                } else {
                    media::audio_mime(Path::new(&format!("file.{}", target.ext))).unwrap_or("audio/mpeg")
                };
                write!(w, "HTTP/1.1 {code}\r\nContent-Type: {mime}\r\nAccept-Ranges: bytes\r\nCache-Control: no-store\r\n")?;
                // WebKit 的音频解码器会先探测 bytes=0-1，再按 Content-Range 跳转。
                if let Some(length) = info.length {
                    chunked = false;
                    write!(w, "Content-Length: {length}\r\n")?;
                } else {
                    w.write_all(b"Transfer-Encoding: chunked\r\n")?;
                }
                if !info.range.is_empty() { write!(w, "Content-Range: {}\r\n", info.range)? }
                w.write_all(b"\r\n")?;
                output = Some(w)
            }
            let w = output.as_mut().unwrap();
            if chunked { chunk(w, data) } else { w.write_all(data)?; w.flush() }
        },
    );
    if result.is_ok() && chunked && let Some(w) = &mut output {
        let _ = chunk(w, &[]);
    }
    request
}

#[cfg(target_os = "windows")]
fn reveal_windows(path: &Path) -> bool {
    use std::ffi::c_void;
    use std::os::windows::ffi::OsStrExt;
    #[link(name = "shell32")]
    unsafe extern "system" {
        fn SHParseDisplayName(
            name: *const u16,
            bind: *mut c_void,
            pidl: *mut *mut c_void,
            attrs: u32,
            out_attrs: *mut u32,
        ) -> i32;
        fn SHOpenFolderAndSelectItems(
            pidl: *const c_void,
            cidl: u32,
            apidl: *const *const c_void,
            flags: u32,
        ) -> i32;
    }
    #[link(name = "ole32")]
    unsafe extern "system" {
        fn CoInitializeEx(reserved: *mut c_void, coinit: u32) -> i32;
        fn CoTaskMemFree(ptr: *mut c_void);
        fn CoUninitialize();
    }
    let wide: Vec<u16> = path
        .as_os_str()
        .encode_wide()
        .chain(std::iter::once(0))
        .collect();
    unsafe {
        let init = CoInitializeEx(std::ptr::null_mut(), 0x2);
        let owns = init == 0 || init == 1;
        let mut pidl: *mut c_void = std::ptr::null_mut();
        let mut ok = false;
        if SHParseDisplayName(
            wide.as_ptr(),
            std::ptr::null_mut(),
            &mut pidl,
            0,
            std::ptr::null_mut(),
        ) == 0
            && !pidl.is_null()
        {
            ok = SHOpenFolderAndSelectItems(pidl, 0, std::ptr::null(), 0) == 0;
            CoTaskMemFree(pidl);
        }
        if owns {
            CoUninitialize();
        }
        ok
    }
}
#[cfg(target_os = "windows")]
fn open_windows(path: &Path) -> bool {
    use std::ffi::c_void;
    use std::os::windows::ffi::OsStrExt;
    #[link(name = "shell32")]
    unsafe extern "system" {
        fn ShellExecuteW(
            hwnd: *mut c_void,
            op: *const u16,
            file: *const u16,
            params: *const u16,
            dir: *const u16,
            show: i32,
        ) -> isize;
    }
    let wide: Vec<u16> = path
        .as_os_str()
        .encode_wide()
        .chain(std::iter::once(0))
        .collect();
    let op: Vec<u16> = "open\0".encode_utf16().collect();
    unsafe {
        ShellExecuteW(
            std::ptr::null_mut(),
            op.as_ptr(),
            wide.as_ptr(),
            std::ptr::null(),
            std::ptr::null(),
            1,
        ) > 32
    }
}
fn reveal(path: &Path, file: bool) -> Result<V> {
    if !file {
        fs::create_dir_all(path)?;
    }
    #[cfg(target_os = "macos")]
    {
        let mut cmd = std::process::Command::new("/usr/bin/open");
        if file {
            cmd.arg("-R");
        }
        if !cmd.arg("--").arg(path).status()?.success() {
            return Err("无法打开文件夹".into());
        }
    }
    #[cfg(target_os = "windows")]
    {
        if file {
            if !reveal_windows(path) {
                std::process::Command::new("explorer")
                    .arg(format!("/select,{}", path.display()))
                    .spawn()?;
            }
        } else if !open_windows(path) {
            std::process::Command::new("explorer").arg(path).spawn()?;
        }
    }
    #[cfg(target_os = "linux")]
    {
        let target = if file {
            path.parent().unwrap_or(path)
        } else {
            path
        };
        if !std::process::Command::new("xdg-open")
            .arg(target)
            .status()
            .map(|s| s.success())
            .unwrap_or(false)
        {
            return Err("无法打开文件夹".into());
        }
    }
    Ok(json!({"ok":true,"path":path}))
}
fn library(req: Request, st: &State, part: &str, q: &str) {
    let (id, action) = part.split_once('/').unwrap_or((part, ""));
    let Ok(id) = id.parse::<i64>() else {
        return fail(req, 404, "无此记录");
    };
    if req.method().as_str() == "DELETE" && action.is_empty() {
        let answer = st.db.lock().unwrap().delete(
            id,
            !matches!(param(q, "delete_file").as_str(), "false" | "0"),
        );
        return send_json(req, answer);
    }
    let Ok(item) = st.db.lock().unwrap().item(id) else {
        return fail(req, 404, "无此记录");
    };
    let path = Path::new(s(&item["path"]));
    match (req.method().as_str(), action) {
        ("GET" | "HEAD", "stream") => {
            if let Some(mime) = media::audio_mime(path) {
                send_file(req, path, mime)
            } else {
                fail(req, 404, "未知音频格式")
            }
        }
        ("POST", "reveal") => send_json(req, reveal(path, true)),
        ("GET", "cover") => image_reply(
            req,
            media::embedded(path, true).or_else(|| media::cover(&item, false)),
            Some(&item),
        ),
        ("GET", "lyrics") => {
            let mut source = "本地文件";
            let mut lrc = if path.is_file() {
                fs::read(path.with_extension("lrc"))
                    .map(|v| media::decode_lrc(&v))
                    .unwrap_or_default()
            } else {
                String::new()
            };
            if lrc.trim().is_empty() {
                lrc = media::embedded(path, false)
                    .and_then(|d| String::from_utf8(d).ok())
                    .unwrap_or_default();
                source = "内嵌标签";
            }
            let data = if lrc.trim().is_empty() {
                lyrics(&st.db, &item)
            } else {
                json!({"lrc":lrc,"source":source,"matched":false})
            };
            send_json(req, Ok(data))
        }
        _ => fail(req, 404, "无此操作"),
    }
}
fn image_reply(req: Request, bytes: Option<Vec<u8>>, item: Option<&V>) {
    let Some(data) = bytes else {
        return fail(req, 404, "没有可用封面");
    };
    let Some((ext, mime)) = media::picture(&data) else {
        return fail(req, 404, "未知封面格式");
    };
    let mut res = Response::from_data(data)
        .with_header(header("Content-Type", mime))
        .with_header(header("Cache-Control", "private, max-age=3600"))
        .with_header(header("X-Content-Type-Options", "nosniff"));
    if let Some(t) = item {
        res = res.with_header(header(
            "Content-Disposition",
            &format!(
                "attachment; filename=\"cover.{ext}\"; filename*=UTF-8''{}.{ext}",
                net::encode(&media::name(t))
            ),
        ))
    }
    let _ = req.respond(res);
}

fn api(st: &State, method: &str, path: &str, q: &str, body: V) -> Result<V> {
    let db = &st.db;
    match (method, path) {
        ("GET", "health") => {
            let jobs = st.jobs.lock().unwrap().snapshot();
            let db = db.lock().unwrap();
            let cfg = db.settings()?;
            Ok(
                json!({"app":"ShiYin","app_cn":"拾音","version":env!("CARGO_PKG_VERSION"),"uptime":st.start.elapsed().as_secs(),
              "sources":sources::list(&serde_json::from_str(sources::SITES)?).len(),"active_jobs":sources::list(&jobs["active"]).len(),
              "library":db.stats()?,"music_dir":cfg["save_dir"],"mirror_enabled":cfg["mirror_enabled"]}),
            )
        }
        ("GET", "sources") => Ok(json!({"sources":serde_json::from_str::<V>(sources::SITES)?})),
        ("GET", "settings") => db.lock().unwrap().settings(),
        ("PUT", "settings") => db.lock().unwrap().update(&body),
        ("POST", "open-folder") => {
            let cfg = db.lock().unwrap().settings()?;
            reveal(Path::new(s(&cfg["save_dir"])), false)
        }
        ("GET", "library") => db.lock().unwrap().library(
            param(q, "q").trim(),
            param(q, "limit").parse().unwrap_or(200),
        ),
        ("POST", "playlist") => {
            let (mut v, tracks) = sources::playlist(s(&body["url"]))?;
            v["tracks"] = db.lock().unwrap().remember(tracks)?;
            Ok(v)
        }
        ("GET", "downloads") => Ok(st.jobs.lock().unwrap().snapshot()),
        ("POST", "downloads") => {
            let items = sources::list(&body["items"]);
            if !(1..=100).contains(&items.len()) {
                return Err("一次请选择 1 到 100 首".into());
            }
            let tracks: Vec<_> = {
                let db = db.lock().unwrap();
                items
                    .iter()
                    .filter_map(|item| db.track(s(&item["uid"])).ok())
                    .collect()
            };
            if tracks.is_empty() {
                return Err("搜索结果已过期，请重新搜索".into());
            }
            Ok(st
                .jobs
                .lock()
                .unwrap()
                .enqueue(tracks, body["quality"].as_str().unwrap_or("lossless")))
        }
        ("DELETE", p) if p.starts_with("downloads/") => st.jobs.lock().unwrap().cancel(&p[10..]),
        ("POST", "preview-check") => preview_check(st, &body),
        ("DELETE", "local/folders") => {
            let path = db::expand(&std::env::var("SHIYIN_HOME").unwrap_or("~/.shiyin".into())).join("folders.txt");
            let _ = fs::write(path, "");
            Ok(json!({"ok":true}))
        }
        ("POST", "local/folders") => {
            let dir = s(&body["path"]).to_string();
            if dir.is_empty() || !Path::new(&dir).is_dir() { return Err("目录不存在".into()); }
            let path = db::expand(&std::env::var("SHIYIN_HOME").unwrap_or("~/.shiyin".into())).join("folders.txt");
            let mut lines = fs::read_to_string(&path).unwrap_or_default().lines().map(str::to_string).collect::<Vec<_>>();
            if !lines.contains(&dir) { lines.push(dir.clone()); }
            let _ = fs::write(path, lines.join("\n"));
            Ok(json!({"ok":true,"path":dir}))
        }
        _ => Err("无此操作".into()),
    }
}
fn update_check() -> Result<V> {
    let current = env!("CARGO_PKG_VERSION").to_string();
    let mut out = json!({"current":current,"latest":current,"has_update":false,
        "url":"https://github.com/anson55sky/MusicDockAndroid/releases/latest","notes":"","published_at":""});
    if let Ok(v) = net::get("https://api.github.com/repos/anson55sky/MusicDockAndroid/releases/latest", "") {
        let tag = s(&v["tag_name"]).trim_start_matches(['v','V']).to_string();
        if !tag.is_empty() {
            fn parts(x: &str) -> Vec<u32> { x.split('.').filter_map(|p| p.parse().ok()).collect() }
            let a = parts(&tag);
            let b = parts(&current);
            let greater = (0..a.len().max(b.len())).map(|i| (a.get(i).copied().unwrap_or(0), b.get(i).copied().unwrap_or(0)))
                .find(|(x,y)| x != y).map(|(x,y)| x > y).unwrap_or(false);
            out["latest"] = json!(tag);
            out["has_update"] = json!(greater);
            out["notes"] = v["body"].clone();
            out["published_at"] = v["published_at"].clone();
            if !s(&v["html_url"]).is_empty() { out["url"] = v["html_url"].clone(); }
        }
    }
    Ok(out)
}

fn preview_check(st: &State, body: &V) -> Result<V> {
    static CACHE: std::sync::OnceLock<Mutex<std::collections::HashMap<String, (bool, Instant)>>> = std::sync::OnceLock::new();
    let cache = CACHE.get_or_init(|| Mutex::new(std::collections::HashMap::new()));
    let mut out = serde_json::Map::new();
    let items: Vec<String> = body["uids"].as_array().map(|a| a.iter().take(20).map(|v| s(v).to_string()).collect()).unwrap_or_default();
    for uid in items {
        let hit = cache.lock().unwrap().get(&uid).cloned();
        let ok = if let Some((ok, at)) = hit {
            if at.elapsed() < Duration::from_secs(900) { ok }
            else { probe_preview(st, &uid) }
        } else { probe_preview(st, &uid) };
        if let Some((_, at)) = cache.lock().unwrap().get_mut(&uid) { *at = Instant::now(); }
        else { cache.lock().unwrap().insert(uid.clone(), (ok, Instant::now())); }
        out.insert(uid, json!(ok));
    }
    Ok(json!({"results":out,"checked":out.len()}))
}

fn probe_preview(st: &State, uid: &str) -> bool {
    let mut t = match st.db.lock().unwrap().track(uid) { Ok(t) => t, Err(_) => return false };
    sources::resolve(&mut t, true, true).is_ok() || sources::resolve(&mut t, false, false).is_ok()
}

fn local_songs(st: &State) -> V {
    let home = db::expand(&std::env::var("SHIYIN_HOME").unwrap_or("~/.shiyin".into()));
    let mut dirs = vec![
        db::expand(&std::env::var("SHIYIN_MUSIC_DIR").unwrap_or("~/Music/拾音".into())),
        db::expand("~/Music"),
        db::expand("~/Downloads"),
        db::expand("~/Desktop"),
        db::expand("~/Documents"),
        db::expand("~"),
        home.clone(),
    ];
    // 用户通过「选目录」添加的文件夹
    for line in fs::read_to_string(home.join("folders.txt")).unwrap_or_default().lines() {
        let p = Path::new(line.trim());
        if p.is_dir() { dirs.push(p.to_path_buf()); }
    }
    let exts = ["mp3","flac","m4a","aac","ogg","opus","wav"];
    let mut items = Vec::new();
    let mut files = st.local.lock().unwrap();
    fn walk(dir: &Path, depth: u32, exts: &[&str], label: &str,
            files: &mut std::collections::HashMap<String, PathBuf>, items: &mut Vec<V>) {
        if depth > 3 || items.len() >= 1000 { return; }
        let Ok(rd) = fs::read_dir(dir) else { return };
        for entry in rd.flatten() {
            if items.len() >= 1000 { return; }
            let path = entry.path();
            if path.is_dir() {
                walk(&path, depth + 1, exts, label, files, items);
            } else if path.is_file() {
                let ext = path.extension().and_then(|e| e.to_str()).unwrap_or("").to_lowercase();
                if !exts.contains(&ext.as_str()) { continue; }
                let name = path.file_stem().and_then(|e| e.to_str()).unwrap_or("未知曲目").to_string();
                let id = format!("d:{}", path.to_string_lossy());
                files.insert(id.clone(), path.clone());
                let size = fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
                items.push(json!({"id":id,"title":name,"artist_text":"本地音乐","album":"","duration":0,
                    "size":size,"ext":ext,"origin":label}));
            }
        }
    }
    let mut seen = std::collections::HashSet::new();
    for dir in dirs {
        if !seen.insert(dir.clone()) { continue; }
        let label = dir.file_name().and_then(|e| e.to_str()).unwrap_or("本地").to_string();
        walk(&dir, 0, &exts, &label, &mut files, &mut items);
    }
    json!({"items":items,"folders":[],"count":items.len(),"permission":true})
}

pub fn handle(mut req: Request, st: &State) {
    let (raw, q) = req.url().split_once('?').unwrap_or((req.url(), ""));
    let Some(local) = raw.strip_prefix(&st.prefix) else {
        return fail(req, 403, "禁止访问");
    };
    if value(&req, "Host") != st.host {
        return fail(req, 403, "禁止访问");
    }
    let method = req.method().as_str().to_owned();
    if method == "GET" || method == "HEAD" {
        if local.is_empty() {
            return asset(req, &st.web, "index.html");
        }
        if let Some(name) = local.strip_prefix("static/") {
            let name = name.to_owned();
            return asset(req, &st.web, &name);
        }
    }
    if method == "POST" && local == "desktop/file-tags" {
        let mut body = Vec::new();
        if req
            .as_reader()
            .take(1048577)
            .read_to_end(&mut body)
            .is_err()
            || body.len() > 1048576
        {
            return fail(req, 413, "请求体过大");
        }
        let filename = String::from_utf8_lossy(&body);
        let path = Path::new(filename.as_ref());
        let tags = if path.is_absolute() && path.is_file() && media::audio_mime(path).is_some() {
            media::tags(path).unwrap_or_else(|_| json!({}))
        } else {
            json!({})
        };
        return send_json(req, Ok(tags));
    }
    let Some(path) = local.strip_prefix("api/") else {
        return fail(req, 404, "接口不存在");
    };
    let (path, q) = (path.to_owned(), q.to_owned());
    if path == "local/stream" {
        let id = param(&q, "id");
        let file = st.local.lock().unwrap().get(&id).cloned();
        let Some(file) = file else {
            return fail(req, 404, "本地歌曲不存在或已移动");
        };
        let mime = media::audio_mime(&file).unwrap_or("audio/mpeg");
        return send_file(req, &file, mime);
    }
    if path == "local" {
        static LOCAL_CACHE: std::sync::OnceLock<Mutex<(Instant, V)>> = std::sync::OnceLock::new();
        let cache = LOCAL_CACHE.get_or_init(|| Mutex::new((Instant::now() - Duration::from_secs(600), V::Null)));
        let force = param(&q, "refresh") == "1";
        let hit = {
            let c = cache.lock().unwrap();
            if !force && c.0.elapsed() < Duration::from_secs(60) && !c.1.is_null() { Some(c.1.clone()) } else { None }
        };
        let value = match hit { Some(v) => v, None => {
            let v = local_songs(st);
            *cache.lock().unwrap() = (Instant::now(), v.clone());
            v
        }};
        return send_json(req, Ok(value));
    }
    if path == "update" {
        return send_json(req, update_check());
    }
    if let Some(id) = path.strip_prefix("local/") {
        let file = st.local.lock().unwrap().get(id).cloned();
        let Some(file) = file else {
            return fail(req, 404, "文件不存在");
        };
        let mime = media::audio_mime(&file).unwrap_or("text/plain; charset=utf-8");
        return send_file(req, &file, mime);
    }
    if let Some(rest) = path.strip_prefix("library/") {
        return library(req, st, rest, &q);
    }
    if method == "GET" {
        if path == "events" {
            let _ = updates(req, &st.jobs);
            return;
        }
        if matches!(path.as_str(), "search" | "search/stream") {
            let _ = search(req, st, &q, path.ends_with("/stream"));
            return;
        }
        if let Some((op, key)) = path.split_once('/')
            && matches!(op, "artwork" | "preview" | "lyrics" | "track")
        {
            let Ok(t) = st.db.lock().unwrap().track(&decode(key)) else {
                return fail(req, 404, "搜索结果已过期");
            };
            return match op {
                "preview" => preview(req, t),
                "artwork" => image_reply(req, media::cover(&t.0, false), None),
                "lyrics" => send_json(req, Ok(json!({"track":t.0,"lyrics":lyrics(&st.db,&t.0)}))),
                _ => send_json(req, Ok(json!({"track":t.0}))),
            };
        }
    }
    let mut body = Vec::new();
    if req
        .as_reader()
        .take(1048577)
        .read_to_end(&mut body)
        .is_err()
        || body.len() > 1048576
    {
        return fail(req, 413, "请求体过大");
    }
    let payload = if body.is_empty() {
        V::Null
    } else if let Ok(v) = serde_json::from_slice(&body) {
        v
    } else {
        return fail(req, 400, "请求格式无效");
    };
    send_json(req, api(st, &method, &path, &q, payload))
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn seek() {
        assert_eq!(range("bytes=2-20", 8), Some((2, 7)));
        assert_eq!(range("bytes=-4", 8), Some((4, 7)));
        assert_eq!(range("bytes=4-", 8), Some((4, 7)));
        for x in [
            "bytes=0-1,3-7",
            "bytes=-0",
            "bytes=30-",
            "bytes=3-1",
            "bytes=-",
        ] {
            assert_eq!(range(x, 8), None)
        }
        assert_eq!(range("bytes=0-", 0), None);
    }
}
