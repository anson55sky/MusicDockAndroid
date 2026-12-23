import SwiftUI
import UniformTypeIdentifiers

@main
struct MusicDock: App {
    @StateObject private var player = Player()
    @StateObject private var auth = Authorization()
    var body: some Scene {
        WindowGroup {
            Home(p:player)
                .environmentObject(auth)
                .onOpenURL { url in Task { await auth.receive(url) } }
                .preferredColorScheme(.dark)
                .tint(.gold)
        }
    }
}

extension Color {
    static let gold = Color(red:1,green:0.84,blue:0.65)
    static let ice = Color(red:0.66,green:0.82,blue:1)
    static let ink = Color(red:0.03,green:0.035,blue:0.055)
}
extension View {
    func glass(_ r: CGFloat = 24) -> some View {
        background(LinearGradient(colors:[Color(white:0.18),Color(red:0.08,green:0.11,blue:0.17)],startPoint:.topLeading,endPoint:.bottomTrailing),
                   in:RoundedRectangle(cornerRadius:r,style:.continuous))
            .overlay(RoundedRectangle(cornerRadius:r,style:.continuous).stroke(.white.opacity(0.16),lineWidth:1))
    }
}

struct Artwork: View {
    let song: Track
    @State private var cover: UIImage?
    var body: some View {
        ZStack {
            Color.white.opacity(0.08)
            if let cover { Image(uiImage:cover).resizable().scaledToFill() }
            else { Image(systemName:"waveform").foregroundColor(.gold) }
        }
        .frame(width:48,height:48).clipShape(RoundedRectangle(cornerRadius:11))
        .task(id:song.id) {
            cover = nil
            let image = await Library.cover(song)
            if !Task.isCancelled { cover = image }
        }
    }
}

private enum Panel: String, Identifiable {
    case settings = "设置", sources = "搜索音源", lyrics = "同步歌词", queue = "播放列表", files = "文件管理", playlist = "导入歌单"
    var id: String { rawValue }
}
struct Home: View {
    @ObservedObject var p: Player
    @EnvironmentObject private var auth: Authorization
    @Environment(\.scenePhase) private var phase
    @AppStorage("sources") private var sources = 4863
    @AppStorage("motion") private var motion = true
    @AppStorage("lossless") private var high = true
    @State private var history: [String] = UserDefaults.standard.stringArray(forKey: "shiyin.searchHistory") ?? []
    @State private var updateAvailable = false
    @State private var updateUrl = "https://github.com/anson55sky/MusicDockAndroid/releases/latest"
    @State private var updateLatest = ""
    @Environment(\.openURL) private var openURL
    @State private var query = ""
    @State private var link = ""
    @State private var filter = ""
    @State private var showLocal = false
    @State private var sourceFilter = -1
    @State private var dragging: Double?
    @State private var panel: Panel?
    @State private var file: Track?
    @State private var deleting = false
    @State private var picking = false
    @State private var pickingFolder = false
    @State private var batch = false
    @State private var selected = Set<String>()
    @FocusState private var keyboard: Bool

    private var shown: [Track] {
        if p.tab == 1 { return sourceFilter < 0 ? p.results : p.results.filter { $0.source == sourceFilter } }
        if p.tab == 2 { return (showLocal ? p.localTracks : p.library).filter { filter.isEmpty || ($0.title+" "+$0.artist).localizedCaseInsensitiveContains(filter) } }
        return p.jobs.map(\.item)
    }
    private func symbol(_ name: String, _ label: String, size: CGFloat = 18, _ action: @escaping () -> Void) -> some View {
        Button(action:action) {
            Image(systemName:name).font(.system(size:size,weight:.medium)).frame(width:44,height:44).contentShape(Rectangle())
        }.accessibilityLabel(label)
    }
    func change(_ tab: Int) {
        p.tab = tab; batch = false; selected.removeAll(); keyboard = false
    }
    private func checkUpdate(_ manual: Bool = false) {
        let url = URL(string: "https://api.github.com/repos/anson55sky/MusicDockAndroid/releases/latest")!
        Task {
            do {
                let (data, _) = try await URLSession.shared.data(from: url)
                guard let json = try JSONSerialization.jsonObject(with: data) as? [String:Any] else { return }
                let tag = (json["tag_name"] as? String ?? "").trimmingCharacters(in: CharacterSet(charactersIn:"vV"))
                let current = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "2.2.1"
                func parts(_ x: String) -> [Int] { x.split(separator:".").compactMap { Int($0) } }
                let a = parts(tag), b = parts(current)
                let newer = (0..<max(a.count,b.count)).map { (a.indices.contains($0) ? a[$0] : 0, b.indices.contains($0) ? b[$0] : 0) }
                    .first { $0.0 != $0.1 }.map { $0.0 > $0.1 } ?? false
                if !newer {
                    if manual { await MainActor.run { p.message = "已是最新版本 v\(current)" } }
                    return
                }
                if !manual && UserDefaults.standard.string(forKey: "shiyin.ignoredVersion") == tag { return }
                await MainActor.run {
                    updateLatest = tag
                    updateUrl = (json["html_url"] as? String) ?? updateUrl
                    updateAvailable = true
                }
            } catch {
                if manual { await MainActor.run { p.message = "检查更新失败，请稍后再试" } }
            }
        }
    }
    private func runSearch() {
        let text = query.trimmingCharacters(in: .whitespacesAndNewlines)
        if !text.isEmpty {
            history = ([text] + history.filter { $0 != text }).prefix(10).map { $0 }
            UserDefaults.standard.set(history, forKey: "shiyin.searchHistory")
        }
        sourceFilter = -1; change(1); p.search(query,mask:sources)
    }
    private func save(_ song: Track) {
        if let local = p.saved(song) { file = local; panel = .files }
        else { p.enqueue([song]); change(3) }
    }
    private func select(_ song: Track) {
        if selected.contains(song.id) { selected.remove(song.id) } else { selected.insert(song.id) }
    }

    var body: some View {
        VStack(spacing:0) {
            header.padding(.horizontal,16).padding(.vertical,6)
            if p.tab == 0 {
                now
            } else {
                browser
                HStack(spacing:6) {
                    Button { change(0) } label: {
                        HStack {
                            Image(systemName:"waveform").foregroundColor(.gold)
                            Text(p.current.title).foregroundColor(.white).font(.subheadline.bold()).lineLimit(1)
                            Spacer()
                        }.contentShape(Rectangle())
                    }
                    symbol(playIcon,playLabel,p.toggle)
                    symbol("forward.end.fill","下一首") { p.step(1) }
                }.padding(.horizontal,16).background(.white.opacity(0.07))
            }
            bottom
        }
        .foregroundColor(.white)
        .background(Color.ink.ignoresSafeArea())
        .buttonStyle(.plain)
        .sheet(item:$panel) { page in
            NavigationStack {
                panelBody(page).navigationTitle(page.rawValue).navigationBarTitleDisplayMode(.inline)
                    .toolbar { ToolbarItem(placement:.confirmationAction) { Button("完成") { panel = nil } } }
            }.presentationDetents([.medium,.large]).preferredColorScheme(.dark)
                .alert("拾音",isPresented:Binding(get:{auth.message != nil},set:{ if !$0 { auth.message = nil } })) {
                    Button("知道了",role:.cancel) {}
                } message: { Text(auth.message ?? "") }
        }
        .onChange(of:auth.message) { value in
            if panel == nil, let value { p.message = value; auth.message = nil }
        }
        .alert("拾音",isPresented:Binding(get:{p.message != nil},set:{ if !$0 { p.message = nil } })) {
            Button("知道了",role:.cancel) {}
        } message: { Text(p.message ?? "") }
        .task { checkUpdate() }
        .alert("发现新版本",isPresented:$updateAvailable) {
            Button("立即更新") {
                if let u = URL(string:updateUrl) { openURL(u) }
                UserDefaults.standard.removeObject(forKey:"shiyin.ignoredVersion")
            }
            Button("暂不更新",role:.cancel) {
                UserDefaults.standard.set(updateLatest,forKey:"shiyin.ignoredVersion")
            }
        } message: { Text("当前版本可更新到 v\(updateLatest)，前往 GitHub Release 下载安装。") }
        .fileImporter(isPresented:$picking,allowedContentTypes:[.audio,UTType(filenameExtension:"lrc") ?? .plainText],allowsMultipleSelection:true) { result in
            switch result {
            case .success(let urls): p.importFiles(urls); change(3)
            case .failure: p.message = "无法打开文件"
            }
        }
        .fileImporter(isPresented:$pickingFolder,allowedContentTypes:[.folder],allowsMultipleSelection:false) { result in
            switch result {
            case .success(let urls):
                guard let u = urls.first else { return }
                guard u.startAccessingSecurityScopedResource() else { p.message = "无法读取所选目录"; return }
                if let data = try? u.bookmarkData(options: [], includingResourceValuesForKeys: nil, relativeTo: nil) {
                    LocalScanner.addBookmark(data)
                    showLocal = true
                    p.scanLocal()
                    p.message = "已添加目录：\(u.lastPathComponent)"
                }
                u.stopAccessingSecurityScopedResource()
            case .failure: p.message = "无法选择目录"
            }
        }
    }
    private var header: some View {
        HStack(spacing:10) {
            Image(systemName:"waveform").font(.headline.bold()).foregroundColor(.ink)
                .frame(width:34,height:34).background(LinearGradient(colors:[.white,.gold],startPoint:.topLeading,endPoint:.bottomTrailing),in:Circle())
            VStack(alignment:.leading,spacing:2) {
                Text("拾音").font(.headline).tracking(2)
                Text("SHIYIN").font(.system(size:9,weight:.medium)).tracking(1.3).foregroundColor(.secondary)
            }
            Spacer()
            HStack(spacing:0) {
                symbol("slider.horizontal.3","设置") { panel = .settings }
                symbol("text.badge.plus","导入歌单") { panel = .playlist }
                symbol("arrow.down.to.line","下载队列") { change(3) }
            }.glass()
        }
    }
    private var bottom: some View {
        HStack(spacing:0) {
            ForEach(0..<3,id:\.self) { i in
                Button { change(i) } label: {
                    HStack(spacing:6) {
                        Image(systemName:["waveform","magnifyingglass","music.note.list"][i]).foregroundColor(p.tab == i ? .gold : .secondary)
                        Text(["正在播放","搜索","曲库"][i]).lineLimit(1).minimumScaleFactor(0.75)
                    }
                    .font(.subheadline.bold()).frame(maxWidth:.infinity,minHeight:44)
                    .background(p.tab == i ? Color.white.opacity(0.15) : .clear,in:Capsule()).contentShape(Capsule())
                }
            }
        }.padding(4).glass(29).padding(.horizontal,16).padding(.vertical,10)
    }
    private var playIcon: String { p.loading ? "stop.fill" : p.playing ? "pause.fill" : "play.fill" }
    private var playLabel: String { p.loading ? "取消加载" : p.playing ? "暂停" : "播放" }
    private var currentLine: Int {
        var low = 0, high = p.verses.count
        let position = Int(p.elapsed * 1000) + 45
        while low < high {
            let mid = (low + high) / 2
            if p.verses[mid].id <= position { low = mid + 1 } else { high = mid }
        }
        return max(0,low-1)
    }
    private var now: some View {
        VStack(spacing:6) {
            Orb(image:p.image,moving:motion && p.playing && phase == .active)
                .frame(maxWidth:.infinity,maxHeight:.infinity).clipped().contentShape(Rectangle())
                .onTapGesture { panel = .lyrics }
            VStack(spacing:5) {
                ForEach(-1...1,id:\.self) { offset in
                    let i = currentLine+offset
                    let line = p.verses.indices.contains(i) ? p.verses[i] : nil
                    Button {
                        if let line { p.seek(Double(line.id)/1000) } else { panel = .lyrics }
                    } label: {
                        Text(offset == 0 && p.loading ? "正在加载…" : line?.text ?? (offset == 0 ? "暂无同步歌词" : " "))
                            .font(offset == 0 ? .title3.bold() : .subheadline)
                            .foregroundColor(offset == 0 ? .white : .secondary)
                            .lineLimit(1).minimumScaleFactor(0.7).frame(maxWidth:.infinity,minHeight:26)
                    }
                }
            }.padding(.horizontal)
            VStack(spacing:4) {
                HStack(spacing:0) {
                    VStack(alignment:.leading,spacing:4) {
                        Text(p.current.title).font(.title3.bold()).lineLimit(1)
                        Text(p.current.artist+"  ·  "+(p.saved(p.current) == nil ? p.current.label : "已下载"))
                            .font(.footnote).foregroundColor(.secondary).lineLimit(1)
                    }
                    Spacer()
                    symbol(p.saved(p.current) == nil ? "arrow.down.to.line" : "checkmark","下载或管理") { save(p.current) }.foregroundColor(.gold)
                    symbol("list.bullet","播放列表") { panel = .queue }
                }
                HStack {
                    Text(clock(Int(dragging ?? p.elapsed)))
                    Slider(value:Binding(get:{ min(dragging ?? p.elapsed,max(1,p.duration)) },set:{ dragging = $0 }),
                           in:0...max(1,p.duration),onEditingChanged:{ active in
                        if !active, let value = dragging { p.seek(value); dragging = nil }
                    }).disabled(p.duration <= 0 || p.loading)
                    Text(clock(Int(p.duration)))
                }.font(.caption.monospacedDigit()).foregroundColor(.secondary)
                HStack {
                    symbol(["repeat","repeat.1","shuffle","arrow.right"][p.mode],"播放模式",size:16) { p.mode = (p.mode+1)%4 }.foregroundColor(.gold)
                    Spacer()
                    symbol("backward.end.fill","上一首",size:20) { p.step(-1) }
                    Spacer()
                    symbol(playIcon,playLabel,size:22,p.toggle)
                        .foregroundColor(.ink).padding(6).background(LinearGradient(colors:[.white,.ice],startPoint:.topLeading,endPoint:.bottomTrailing),in:Circle())
                    Spacer()
                    symbol("forward.end.fill","下一首",size:20) { p.step(1) }
                    Spacer()
                    symbol("quote.bubble","同步歌词",size:17) { panel = .lyrics }
                }
            }.padding(14).glass(27).padding(.horizontal,16)
        }
        .simultaneousGesture(DragGesture(minimumDistance: 60).onEnded { value in
            let dy = value.translation.height, dx = value.translation.width
            guard abs(dy) > 70, abs(dy) > abs(dx) * 1.3 else { return }
            p.step(dy < 0 ? 1 : -1)
        })
    }
    private var browser: some View {
        let tracks = shown
        return VStack(alignment:.leading,spacing:12) {
            Text(["","搜索音乐","本地曲库","下载队列"][p.tab]).font(.title2.bold())
            if p.tab == 1 {
                HStack {
                    Image(systemName:"magnifyingglass").foregroundColor(.ice)
                    TextField("歌曲、歌手或歌单链接",text:$query).focused($keyboard).onSubmit(runSearch).submitLabel(.search)
                    Button("搜索",action:runSearch).font(.subheadline.bold()).foregroundColor(.ink)
                        .padding(.horizontal,16).frame(height:40).background(Color.gold,in:Capsule())
                }.padding(.leading,14).padding(7).glass(20)
                HStack(spacing:8) {
                    Button("音源 \(sources.nonzeroBitCount) ⌄") { panel = .sources }.foregroundColor(.ice)
                    Button(high ? "无损优先" : "标准音质") { high.toggle() }.foregroundColor(.gold)
                    Spacer()
                    Button("导入歌单") { panel = .playlist }
                }.font(.subheadline).padding(.vertical,5)
                if !history.isEmpty {
                    ScrollView(.horizontal,showsIndicators:false) {
                        HStack(spacing:8) {
                            Text("最近").font(.caption2).foregroundColor(.secondary)
                            ForEach(history,id:\.self) { word in
                                Button(word) { query = word; runSearch() }
                                    .font(.caption2).padding(.horizontal,10).padding(.vertical,5)
                                    .background(Color.white.opacity(0.08),in:Capsule())
                            }
                            Button("清空") { history = []; UserDefaults.standard.removeObject(forKey: "shiyin.searchHistory") }.font(.caption2).foregroundColor(.secondary)
                        }
                    }
                }
            }
            if p.tab == 2 {
                HStack(spacing:6) {
                    Button("曲库") { showLocal = false }.foregroundColor(showLocal ? .secondary : .gold)
                    Text("/").foregroundColor(.secondary)
                    Button("本地扫描") { showLocal = true; p.scanLocal() }.foregroundColor(showLocal ? .gold : .secondary)
                    Spacer()
                    if showLocal {
                        Button("选目录") { pickingFolder = true }
                        Button("清空目录") { LocalScanner.clearBookmarks(); p.scanLocal() }
                    }
                }.font(.subheadline.bold())
                TextField("筛选曲库",text:$filter).focused($keyboard).padding(12).glass(16)
            }
            HStack {
                if p.tab == 1 && !p.results.isEmpty && !batch {
                    Menu {
                        Button("全部") { sourceFilter = -1 }
                        ForEach(Set(p.results.map(\.source)).sorted(),id:\.self) { i in
                            Button(Track.names[i]) { sourceFilter = i }
                        }
                    } label: {
                        Text((sourceFilter < 0 ? "全部" : Track.names[sourceFilter])+" ▾").font(.caption.bold()).foregroundColor(.ice)
                    }
                }
                Text(summary(tracks.count)).font(.caption).foregroundColor(.secondary).lineLimit(2)
                Spacer()
                if p.tab == 1 && !tracks.isEmpty {
                    Button(batch ? (selected.isEmpty ? "取消" : "下载所选") : "多选") {
                        if batch && !selected.isEmpty { p.enqueue(tracks.filter { selected.contains($0.id) }); change(3) }
                        else { batch.toggle() }
                    }
                } else if p.tab == 2 { Button(showLocal ? "重新扫描" : "＋ 导入音频") { if showLocal { p.scanLocal() } else { picking = true } } }
                else if p.tab == 3 { Button("清除已结束") { p.clearJobs() } }
            }.font(.subheadline.bold()).foregroundColor(.gold).frame(minHeight:34)
            ScrollView {
                LazyVStack(spacing:0) {
                    ForEach(tracks.indices,id:\.self) { i in
                        let t = tracks[i]
                        trackRow(t,i,tracks).id(t.id)
                        Divider()
                    }
                }
            }.scrollDismissesKeyboard(.interactively)
        }.padding(.horizontal,16).padding(.top,8).frame(maxHeight:.infinity,alignment:.top)
    }
    private func summary(_ count: Int) -> String {
        if p.tab == 3 { return "\(count) 个任务" }
        if p.tab == 2 { return "\(count) 首 · 离线可听" }
        if batch { return "已选 \(selected.count) 首" }
        if p.pending > 0 { return "\(count) 首 · 还有 \(p.pending) 个源搜索中" }
        if p.errors > 0 { return "\(count) 首 · \(p.errors) 个源未响应" }
        return count == 0 ? "搜索后点歌曲试听" : "\(count) 首"
    }
    private func trackRow(_ t: Track,_ i: Int,_ list: [Track]) -> some View {
        let job = p.jobs.first { $0.id == t.id }
        let saved = p.saved(t) != nil
        let busy = job?.finished == false
        let text = [t.label,t.duration > 0 ? clock(t.duration) : "",t.format,t.artist].filter { !$0.isEmpty }.joined(separator:"  ·  ")
        return HStack(spacing:6) {
            Button {
                if batch { select(t) }
                else if p.tab != 3 || saved {
                    if p.tab == 3 { p.play([t],0) } else { p.play(list,i) }
                    change(0)
                }
            } label: {
                HStack(spacing:12) {
                    Artwork(song:t)
                    VStack(alignment:.leading,spacing:6) {
                        Text(t.title).font(.headline).foregroundColor(p.current.id == t.id || selected.contains(t.id) ? .gold : .white)
                        Text(p.tab == 3 ? job?.message ?? "" : text).font(.caption).foregroundColor(.secondary)
                    }.lineLimit(1)
                    Spacer()
                }.contentShape(Rectangle())
            }
            if batch { symbol(selected.contains(t.id) ? "checkmark.circle.fill" : "circle","选择") { select(t) } }
            else if busy { symbol("stop.fill","取消下载") { p.cancel(t.id) } }
            else { symbol(saved ? "ellipsis" : "arrow.down.to.line",saved ? "文件管理" : "下载") { save(t) }.foregroundColor(.gold) }
        }.padding(.vertical,11)
    }
    @ViewBuilder private func panelBody(_ page: Panel) -> some View {
        switch page {
        case .settings:
            Form {
                Toggle("播放时液态球流动",isOn:$motion)
                Toggle("无损优先",isOn:$high)
                Button("检查更新") { checkUpdate(true) }
                Button("搜索音源") { panel = .sources }
                NavigationLink { Accounts() } label: { Label("账号与登录",systemImage:"person.crop.circle") }
                Text("拾音 2.2.1\n示例曲目首次播放从项目仓库读取。导入和下载的歌曲仅保存在应用内，卸载前请先导出。仅保存有权下载的内容。5sing 使用 HTTP，可在音源设置关闭。").font(.footnote).foregroundColor(.secondary)
            }
        case .sources:
            List([0,1,2,3,4,5,6,7,8,9,12],id:\.self) { i in
                Toggle(Track.names[i],isOn:Binding(get:{ sources & (1<<i) != 0 },set:{ on in
                    let next = on ? sources | (1<<i) : sources & ~(1<<i)
                    if next != 0 { sources = next }
                }))
            }
        case .lyrics:
            List(p.verses) { line in
                Button { p.seek(Double(line.id)/1000); panel = nil } label: {
                    HStack { Text(clock(line.id/1000)).font(.caption.monospacedDigit()); Text(line.text) }
                }
            }.overlay { if p.verses.isEmpty { Text("暂无同步歌词") } }
        case .queue:
            List(p.queue.indices,id:\.self) { i in
                Button { p.play(p.queue,i); panel = nil } label: {
                    Text(p.queue[i].title+" · "+p.queue[i].artist).foregroundColor(i == p.index ? .gold : .white)
                }
            }
        case .playlist:
            Form {
                Text("支持网易云、酷我和 QQ 音乐的公开歌单，最多 300 首。")
                TextField("公开歌单链接",text:$link).keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                Button("导入") { query = link; panel = nil; runSearch() }.disabled((try? API.detect(link.trimmingCharacters(in:.whitespacesAndNewlines))) == nil)
            }
        case .files:
            if let file {
                Form {
                    Section(file.title) {
                        ShareLink(item:Library.file(file)) { Label("导出音频",systemImage:"square.and.arrow.up") }
                        if Library.fm.fileExists(atPath:Library.file(file,"lrc").path) { ShareLink("导出歌词",item:Library.file(file,"lrc")) }
                        if Library.fm.fileExists(atPath:Library.file(file,"jpg").path) { ShareLink("导出封面",item:Library.file(file,"jpg")) }
                    }
                    Button("从曲库删除",role:.destructive) { deleting = true }
                }.confirmationDialog("删除应用内的歌曲和关联文件？",isPresented:$deleting,titleVisibility:.visible) {
                    Button("删除",role:.destructive) { p.remove(file); panel = nil }
                }
            }
        }
    }
}
