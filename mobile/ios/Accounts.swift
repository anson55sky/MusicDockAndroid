import SwiftUI
import WebKit

struct Accounts: View {
    @EnvironmentObject private var auth: Authorization
    @State private var activeSite: MusicSite?
    @State private var prompt = false
    @State private var clearing = false
    @State private var revision = 0

    private func lastLogin(_ site: MusicSite) -> String {
        if let status = auth.status(site) { return status }
        guard let date = UserDefaults.standard.object(forKey:site.webKey) as? Date else { return "尚未确认登录" }
        return "上次已登录 · "+date.formatted(date:.numeric,time:.shortened)
    }
    private func clear() {
        clearing = true
        WKWebsiteDataStore.default().removeData(ofTypes:WKWebsiteDataStore.allWebsiteDataTypes(),modifiedSince:.distantPast) {
            for site in MusicSite.all { UserDefaults.standard.removeObject(forKey:site.webKey) }
            clearing = false
            revision += 1
        }
    }
    var body: some View {
        List {
            Section {
                ForEach(MusicSite.all) { site in
                    NavigationLink {
                        SiteOptions(site:site,activeSite:$activeSite)
                    } label: {
                        VStack(alignment:.leading,spacing:5) {
                            Text(site.name).font(.headline)
                            Text(lastLogin(site)).font(.footnote).foregroundStyle(.secondary)
                        }.padding(.vertical,4)
                    }
                }
                .id(revision)
                if MusicSite.all.isEmpty { Text("未能加载平台配置") }
            } footer: {
                Text("在音乐坞内登录，系统会保存官网允许保留的会话。外部登录由对应 App 或浏览器管理。")
            }
            Section {
                Button("清除站内登录",role:.destructive) { prompt = true }
                if clearing { ProgressView() }
            }
        }
        .disabled(clearing).navigationTitle("账号与登录")
        .confirmationDialog("清除五个平台在音乐坞内的网页会话和站点数据？外部 App、浏览器、授权令牌和本地音乐均保留。",isPresented:$prompt,titleVisibility:.visible) {
            Button("清除全部站内登录",role:.destructive,action:clear)
        }
        .fullScreenCover(item:$activeSite,onDismiss:{revision += 1}) { site in
            SiteLogin(site:site)
        }
    }
}

private struct SiteOptions: View {
    @EnvironmentObject private var auth: Authorization
    let site: MusicSite
    @Binding var activeSite: MusicSite?
    @State private var remove = false
    var body: some View {
        Form {
            if site.registration != nil {
                Section {
                    Button("授权音乐坞") { Task { await auth.begin(site) } }
                    if let state = auth.status(site) {
                        Text(state)
                        Button("移除本机授权",role:.destructive) { remove = true }
                    }
                }
            }
            Section {
                if let date = UserDefaults.standard.object(forKey:site.webKey) as? Date {
                    Text("上次已登录 · "+date.formatted(date:.numeric,time:.shortened)).font(.footnote).foregroundStyle(.secondary)
                }
                Button("在音乐坞内登录 / 查看") { activeSite = site }
                Button("打开官方 App 或浏览器") {
                    Task {
                        if !(await auth.openOfficial(site.url)) { activeSite = site }
                    }
                }
            } footer: {
                Text("外部登录不会自动把账号授权给音乐坞。站内登录后，可再次进入官网查看个人内容。")
            }
        }
        .navigationTitle(site.name)
        .confirmationDialog("移除本机令牌？要撤销平台授权，请前往该平台的账号设置。",isPresented:$remove,titleVisibility:.visible) {
            Button("移除",role:.destructive) { auth.remove(site) }
        }
    }
}

@MainActor private final class SiteBrowser: NSObject, ObservableObject, WKNavigationDelegate {
    let site: MusicSite
    let view: WKWebView
    @Published var domain: String
    @Published var status = "正在打开官网…"
    private var generation = 0
    private var ready = false
    private static let script: String = {
        guard let url = Bundle.main.url(forResource:"account-ui",withExtension:"js") else { return "" }
        return (try? String(contentsOf:url,encoding:.utf8)) ?? ""
    }()
    init(_ site: MusicSite) {
        self.site = site
        domain = site.url.host ?? ""
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .default()
        config.defaultWebpagePreferences.preferredContentMode = .desktop
        config.preferences.javaScriptCanOpenWindowsAutomatically = false
        view = WKWebView(frame:.zero,configuration:config)
        super.init()
        view.navigationDelegate = self
        view.allowsBackForwardNavigationGestures = true
        view.load(URLRequest(url:site.url))
    }
    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        if action.targetFrame?.isMainFrame == false { decisionHandler(.allow); return }
        guard let url = action.request.url, site.permits(url) else {
            status = "已阻止站外跳转，可返回后改用官方 App"
            decisionHandler(.cancel); return
        }
        if action.targetFrame == nil {
            decisionHandler(.cancel)
            if action.navigationType == .linkActivated { webView.load(action.request) }
            return
        }
        ready = false
        generation += 1
        domain = url.host ?? ""
        status = "正在打开官网…"
        decisionHandler(.allow)
    }
    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard let url = webView.url,site.permits(url) else { return }
        domain = url.host ?? ""
        ready = true
        inspect()
    }
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if (error as NSError).code != NSURLErrorCancelled { status = "加载失败，请刷新或改用系统浏览器" }
    }
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        status = "页面加载中断，请刷新"
    }
    func inspect(open: Bool = false) {
        guard ready, let url = view.url,site.permits(url), !Self.script.isEmpty else { return }
        generation += 1
        let expected = generation
        view.evaluateJavaScript(Self.script+"('\(site.id)',\(open))") { [weak self] value,_ in
            guard let self, self.generation == expected else { return }
            let prefs = UserDefaults.standard
            switch (value as? NSNumber)?.intValue {
            case 1:
                if (prefs.object(forKey:self.site.webKey) as? Date ?? .distantPast).timeIntervalSinceNow < -60 {
                    prefs.set(Date(),forKey:self.site.webKey)
                }
                self.status = "官网已登录 · 有效期由平台决定"
            case -1:
                prefs.removeObject(forKey:self.site.webKey)
                self.status = "请在官网完成登录 · 可双指缩放"
            default: self.status = "请以官网显示为准 · 可双指缩放"
            }
        }
    }
    func close() {
        generation += 1
        view.stopLoading()
        view.navigationDelegate = nil
    }
}

private struct OfficialPage: UIViewRepresentable {
    let view: WKWebView
    func makeUIView(context: Context) -> WKWebView { view }
    func updateUIView(_ view: WKWebView,context: Context) {}
}

private struct SiteLogin: View {
    @StateObject private var model: SiteBrowser
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    init(site: MusicSite) { _model = StateObject(wrappedValue:SiteBrowser(site)) }
    var body: some View {
        VStack(spacing:6) {
            Text(model.site.name+" · "+model.domain).font(.subheadline.bold()).lineLimit(1).minimumScaleFactor(0.65)
            Text(model.status).font(.caption).foregroundStyle(.secondary)
            OfficialPage(view:model.view)
            HStack {
                Button("返回") { if model.view.canGoBack { model.view.goBack() } else { dismiss() } }
                Spacer()
                Button("官网登录") { model.inspect(open:true) }
                Spacer()
                Button("刷新") { model.view.reload() }
                Spacer()
                Button("完成") { dismiss() }
            }.frame(minHeight:44).padding(.horizontal)
        }
        .padding(.top,8).background(Color.ink).tint(.gold)
        .overlay { if phase != .active { Color.ink.ignoresSafeArea() } }
        .task(id:phase) {
            guard phase == .active else { return }
            while !Task.isCancelled {
                model.inspect()
                do { try await Task.sleep(nanoseconds:3_000_000_000) } catch { break }
            }
        }
        .onDisappear { model.close() }
    }
}
