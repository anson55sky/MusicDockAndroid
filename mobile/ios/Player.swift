import SwiftUI
import AVFoundation
import MediaPlayer

@MainActor
final class Player: ObservableObject {
    @Published var tab = 0
    @Published var results = [Track]()
    @Published var library = Library.load()
    @Published var localTracks = [Track]()
    @Published var jobs = [Job]()
    @Published var pending = 0
    @Published var errors = 0
    @Published var message: String?
    @Published var current = Track.tide
    @Published var queue = [Track.tide]
    @Published var index = 0
    @Published var playing = false
    @Published var loading = false
    @Published var elapsed = 0.0
    @Published var duration = 60.0
    @Published var verses = [Verse]()
    @Published var image: UIImage?
    @Published var mode = 0
    private let audio = AVPlayer()
    private var requests = [String:Task<Void,Never>]()
    private var searches: Task<Void,Never>?
    private var resolving: Task<Void,Never>?
    private var visuals: Task<Void,Never>?
    private var observer: Any?
    private var end, failure, interruption, route: NSObjectProtocol?
    private var status: NSKeyValueObservation?
    private var generation = 0
    private var active = 0
    private var imports = [String:(URL,URL?)]()
    private var high: Bool { UserDefaults.standard.object(forKey:"lossless") as? Bool ?? true }

    init() {
        updateArt(current)
        observer = audio.addPeriodicTimeObserver(forInterval:CMTime(seconds:0.4,preferredTimescale:600),queue:.main) { [weak self] time in
            Task { @MainActor in
                guard let self, self.playing, time.seconds.isFinite else { return }
                self.elapsed = max(0,time.seconds)
                if let d = self.audio.currentItem?.duration.seconds, d.isFinite && d > 0 { self.duration = d }
                self.publish()
            }
        }
        let center = MPRemoteCommandCenter.shared()
        for (command,action) in [(center.playCommand,0),(center.pauseCommand,1),(center.nextTrackCommand,2),(center.previousTrackCommand,3),(center.togglePlayPauseCommand,4)] {
            command.isEnabled = true
            command.addTarget { [weak self] _ in
                Task { @MainActor in
                    guard let self else { return }
                    switch action {
                    case 0: if !self.playing && !self.loading { self.toggle() }
                    case 1: self.pause()
                    case 2: self.step(1)
                    case 3: self.step(-1)
                    default: self.toggle()
                    }
                }
                return .success
            }
        }
        center.changePlaybackPositionCommand.isEnabled = true
        center.changePlaybackPositionCommand.addTarget { [weak self] event in
            guard let e = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            let seconds = e.positionTime
            Task { @MainActor in self?.seek(seconds) }
            return .success
        }
        let nc = NotificationCenter.default
        interruption = nc.addObserver(forName:AVAudioSession.interruptionNotification,object:nil,queue:.main) { [weak self] note in
            if (note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt) == AVAudioSession.InterruptionType.began.rawValue {
                Task { @MainActor in self?.pause() }
            }
        }
        route = nc.addObserver(forName:AVAudioSession.routeChangeNotification,object:nil,queue:.main) { [weak self] note in
            if (note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt) == AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue {
                Task { @MainActor in self?.pause() }
            }
        }
    }
    func saved(_ t: Track) -> Track? { library.first { $0.id == t.id } }

    func search(_ text: String, mask: Int) {
        let word = text.trimmingCharacters(in:.whitespacesAndNewlines)
        guard !word.isEmpty else { message = "请输入歌曲、歌手或公开歌单链接"; return }
        let ids = (word.lowercased().hasPrefix("https://") || word.lowercased().hasPrefix("http://")) ? [9] : (0..<9).filter { mask & (1 << $0) != 0 }
        guard !ids.isEmpty else { message = "至少选择一个音源"; return }
        searches?.cancel()
        results = []; pending = ids.count; errors = 0; tab = 1
        let lossless = high
        searches = Task {
            await withTaskGroup(of: [Track]?.self) { group in
                var remaining = ids.makeIterator()

                for _ in 0..<min(4,ids.count) {
                    if let id = remaining.next() { group.addTask { try? await API.search(id,word,lossless) } }
                }
                for await tracks in group {
                    if Task.isCancelled { group.cancelAll(); return }
                    if let tracks { results += tracks } else { errors += 1 }
                    pending -= 1
                    if let id = remaining.next() { group.addTask { try? await API.search(id,word,lossless) } }
                }
            }
        }
    }
    func enqueue(_ tracks: [Track]) {
        for item in tracks where saved(item) == nil {
            if let i = jobs.firstIndex(where: { $0.id == item.id }) {
                if !jobs[i].finished { continue }
                jobs.remove(at:i)
            }
            jobs.append(Job(item:item))
        }
        pump()
    }
    func scanLocal() {
        localTracks = LocalScanner.scan()
    }
    func importFiles(_ urls: [URL]) {
        var tracks = [Track]()
        for u in urls where u.pathExtension.lowercased() != "lrc" {
            let name = u.deletingPathExtension().lastPathComponent
            let sibling = urls.first { $0.pathExtension.lowercased() == "lrc" && $0.deletingPathExtension().lastPathComponent == name }
            let item = Track(source:10,sid:UUID().uuidString,title:name,artist:"本地音乐")
            imports[item.id] = (u,sibling)
            tracks.append(item)
        }
        if tracks.isEmpty { message = "请选择音频文件，可同时选同名 LRC"; return }
        enqueue(tracks)
    }
    func cancel(_ id: String) {
        if let task = requests[id] { task.cancel() }
        else if let i = jobs.firstIndex(where: { $0.id == id }) {
            jobs[i].finished = true; jobs[i].message = "已取消"
        }
    }
    func clearJobs() {
        for job in jobs where job.finished { imports[job.id] = nil }
        jobs.removeAll { $0.finished }
    }
    private func pump() {
        for job in jobs where !job.finished && requests[job.id] == nil {
            if active >= 2 { break }
            let id = job.id, local = imports[id], lossless = high
            active += 1
            requests[id] = Task {
                var note = "已存入曲库"
                do {
                    let track = try await Library.store(job.item,high:lossless,source:local?.0,lrc:local?.1) { [weak self] text in
                        Task { @MainActor in
                            guard let self, let i = self.jobs.firstIndex(where: { $0.id == id && !$0.finished }) else { return }
                            self.jobs[i].message = text
                        }
                    }
                    library.insert(track,at:0)
                    imports[id] = nil
                } catch {
                    note = Task.isCancelled ? "已取消" : (error as? URLError)?.code == .dataLengthExceedsMaximum ? "仅试听片段，已丢弃" : "保存失败，请检查音源和格式"
                }
                if let i = jobs.firstIndex(where: { $0.id == id }) {
                    jobs[i].message = note
                    jobs[i].finished = true
                }
                active -= 1
                requests[id] = nil
                pump()
            }
        }
    }
    func remove(_ t: Track) {
        guard let local = saved(t) else { return }
        if local.id == current.id {
            pause(); reset()
            current = .tide; index = 0; queue = [.tide]; elapsed = 0; duration = 60
            updateArt(current)
            MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        } else {
            queue.removeAll { $0.id == local.id }
            index = queue.firstIndex(where: { $0.id == current.id }) ?? 0
        }
        library.removeAll { $0.id == local.id }
        jobs.removeAll { $0.id == local.id }
        Library.remove(local)
    }
    private func reset() {
        generation += 1
        resolving?.cancel()
        status = nil
        if let end { NotificationCenter.default.removeObserver(end) }
        if let failure { NotificationCenter.default.removeObserver(failure) }
        audio.pause(); audio.replaceCurrentItem(with:nil)
        playing = false; loading = false
    }
    private func updateArt(_ t: Track) {
        visuals?.cancel()
        image = nil; verses = []
        visuals = Task {
            async let words = Library.lyrics(t)
            let cover = await Library.cover(t)
            guard !Task.isCancelled else { return }
            image = cover
            let lines = await words
            if !Task.isCancelled { verses = Verse.parse(lines) }
        }
    }
    func play(_ list: [Track], _ i: Int) {
        guard list.indices.contains(i) else { return }
        reset()
        queue = list; index = i; elapsed = 0; loading = true
        let ticket = generation, item = saved(list[i]) ?? list[i], lossless = high
        current = item; duration = Double(item.duration); updateArt(item)
        resolving = Task {
            do {
                let location: URL
                if item.file.isEmpty {
                    if !item.external.isEmpty {
                        guard let u = LocalScanner.playableURL(item.external) else { throw URLError(.badURL) }
                        location = u
                    } else { location = try await API.resolve(item,lossless) }
                }
                else { location = Library.file(item) }
                guard !Task.isCancelled, ticket == generation else { return }
                let media = AVPlayerItem(url:location)
                let nc = NotificationCenter.default
                end = nc.addObserver(forName:.AVPlayerItemDidPlayToEndTime,object:media,queue:.main) { [weak self] _ in
                    Task { @MainActor in
                        guard let self, self.generation == ticket else { return }
                        if self.mode == 1 { self.seek(0); self.start() }
                        else { self.step(1) }
                    }
                }
                failure = nc.addObserver(forName:.AVPlayerItemFailedToPlayToEndTime,object:media,queue:.main) { [weak self] _ in
                    Task { @MainActor in self?.failed(ticket) }
                }
                status = media.observe(\.status,options:[.new,.initial]) { [weak self] item,_ in
                    let value = item.status
                    Task { @MainActor in
                        guard let self, ticket == self.generation else { return }
                        if value == .readyToPlay && self.loading { self.start() }
                        if value == .failed { self.failed(ticket) }
                    }
                }
                audio.replaceCurrentItem(with:media)
            } catch { failed(ticket) }
        }
    }
    private func failed(_ ticket: Int) {
        guard generation == ticket else { return }
        reset(); message = "暂时无法播放，请检查网络或更换音源"
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
    }
    func step(_ delta: Int) {
        guard !queue.isEmpty else { return }
        if mode == 3 {
            let next = index + delta
            if next < 0 || next >= queue.count { pause(); return }
            play(queue, next)
            return
        }
        let offset = mode == 2 && queue.count > 1 ? Int.random(in:1..<queue.count) : delta
        play(queue,(index+offset+queue.count)%queue.count)
    }
    func pause() {
        if loading { reset() }
        else { audio.pause(); playing = false }
        publish()
    }
    private func start() {
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback,mode:.default)
            try session.setActive(true)
            if let d = audio.currentItem?.duration.seconds, d.isFinite && d>0 { duration = d }
            audio.play(); playing = true; loading = false
            publish()
        } catch { failed(generation) }
    }
    func toggle() {
        if loading || playing { pause() }
        else if audio.currentItem != nil { start() }
        else { play(queue,index) }
    }
    func seek(_ seconds: Double) {
        guard audio.currentItem != nil else { message = "请先播放歌曲"; return }
        elapsed = min(max(0,seconds),max(duration,0))
        audio.seek(to:CMTime(seconds:elapsed,preferredTimescale:600))
        publish()
    }
    private func publish() {
        var info: [String:Any] = [
            MPMediaItemPropertyTitle:current.title,MPMediaItemPropertyArtist:current.artist,
            MPMediaItemPropertyPlaybackDuration:duration,MPNowPlayingInfoPropertyElapsedPlaybackTime:elapsed,
            MPNowPlayingInfoPropertyPlaybackRate:playing ? 1.0 : 0.0
        ]
        if let image {
            info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize:image.size) { _ in image }
        }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
    }
}
