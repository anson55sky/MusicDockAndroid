import Foundation
import AVFoundation
import UIKit
import ImageIO

struct Job: Identifiable {
    let item: Track
    var message = "排队中"
    var finished = false
    var id: String { item.id }
}

final class Transfer: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
    let progress: @Sendable (String) -> Void
    private var last = Date.distantPast
    init(_ progress: @escaping @Sendable (String) -> Void) { self.progress = progress }
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {}
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64,
                    totalBytesWritten current: Int64, totalBytesExpectedToWrite total: Int64) {
        guard Date().timeIntervalSince(last) > 0.45 else { return }
        last = Date()
        progress(total > 0 ? "\(current*100/total)%" : "\(current/1024) KB")
    }
}

enum Library {
    static let fm = FileManager.default
    static let root = fm.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0].appendingPathComponent("MusicDock",isDirectory:true)
    static func file(_ t: Track, _ ext: String? = nil) -> URL {
        let audio = root.appendingPathComponent(t.file)
        if let ext { return audio.deletingPathExtension().appendingPathExtension(ext) }
        return audio
    }
    static func load() -> [Track] {
        try? fm.createDirectory(at:root,withIntermediateDirectories:true)
        var storage = root, flags = URLResourceValues()
        flags.isExcludedFromBackup = true
        try? storage.setResourceValues(flags)
        let urls = (try? fm.contentsOfDirectory(at:root, includingPropertiesForKeys:[.creationDateKey])) ?? []
        return urls.filter { $0.pathExtension == "json" }.sorted {
            ((try? $0.resourceValues(forKeys:[.creationDateKey]).creationDate) ?? .distantPast) >
            ((try? $1.resourceValues(forKeys:[.creationDateKey]).creationDate) ?? .distantPast)
        }.compactMap { u in
            guard let data = try? Data(contentsOf:u), let t = try? JSONDecoder().decode(Track.self,from:data),
                  !t.file.isEmpty, !t.file.contains("/"), file(t,"json") == u, fm.fileExists(atPath:file(t).path) else { return nil }
            return t
        }
    }
    static func remove(_ t: Track) {
        guard !t.file.isEmpty else { return }
        for u in [file(t), file(t,"json"), file(t,"jpg"), file(t,"lrc")] { try? fm.removeItem(at:u) }
    }
    static func lyrics(_ t: Track) async -> String {
        if !t.file.isEmpty { return (try? String(contentsOf:file(t,"lrc"), encoding:.utf8)) ?? "" }
        return (try? await API.lyrics(t)) ?? ""
    }
    static let covers: NSCache<NSString,UIImage> = {
        let c = NSCache<NSString,UIImage>()
        c.totalCostLimit = 4*1024*1024
        c.countLimit = 36
        return c
    }()
    static func thumbnail(_ data: Data) -> UIImage? {
        let options: [CFString:Any] = [kCGImageSourceThumbnailMaxPixelSize:384,kCGImageSourceCreateThumbnailFromImageAlways:true,
                                       kCGImageSourceCreateThumbnailWithTransform:true,kCGImageSourceShouldCacheImmediately:true]
        guard let source = CGImageSourceCreateWithData(data as CFData,nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source,0,options as CFDictionary) else { return nil }
        return UIImage(cgImage:image)
    }
    static func cover(_ t: Track) async -> UIImage? {
        if let image = covers.object(forKey:t.id as NSString) { return image }
        let data: Data?
        if t.source == 11, let url = Bundle.main.url(forResource:"tide",withExtension:"jpg") { data = try? Data(contentsOf:url) }
        else if !t.file.isEmpty { data = try? Data(contentsOf:file(t,"jpg")) }
        else if !t.cover.isEmpty { data = try? await API.bytes(t.cover) }
        else { return nil }
        guard let raw = data, let image = thumbnail(raw) else { return nil }
        covers.setObject(image,forKey:t.id as NSString,cost:Int(image.size.width * image.size.height * 4))
        return image
    }
    static func format(_ url: URL) throws -> String {
        let input = try FileHandle(forReadingFrom:url)
        defer { try? input.close() }
        guard let b = try input.read(upToCount:16), b.count >= 12 else { throw URLError(.cannotDecodeContentData) }
        let h = String(decoding:b.prefix(4),as:UTF8.self)
        if h == "fLaC" { return "flac" }
        if h == "RIFF" { return "wav" }
        if h == "FORM" { return "aiff" }
        if String(decoding:b[4..<8],as:UTF8.self) == "ftyp" { return "m4a" }
        if b[0] == 255 && b[1] & 0xf6 == 0xf0 { return "aac" }
        if h.hasPrefix("ID3") || (b[0] == 255 && b[1] & 0xe0 == 0xe0) { return "mp3" }
        throw URLError(.cannotDecodeContentData)
    }

    static func store(_ t: Track, high: Bool, source: URL? = nil, lrc: URL? = nil,
                      progress: @escaping @Sendable (String) -> Void) async throws -> Track {
        let access = source?.startAccessingSecurityScopedResource() ?? false
        defer { if access { source?.stopAccessingSecurityScopedResource() } }
        let input: URL
        if let source { input = source }
        else {
            let target = try await API.resolve(t,high)
            var r = URLRequest(url:target)
            r.timeoutInterval = 75
            if target.host == "ccmixter.org" { r.setValue("https://ccmixter.org/",forHTTPHeaderField:"Referer") }
            let (tmp,res) = try await URLSession.shared.download(for:r, delegate:Transfer(progress))
            guard let response = res as? HTTPURLResponse, response.statusCode == 200 else {
                try? fm.removeItem(at:tmp)
                throw URLError(.badServerResponse)
            }
            input = tmp
        }
        defer { if source == nil { try? fm.removeItem(at:input) } }
        try Task.checkCancellation()
        let ext = try format(input)
        var saved = t
        let name = (t.artist+" - "+t.title).components(separatedBy:CharacterSet(charactersIn:"/:\\")).joined(separator:"_")
        saved.file = String(name.unicodeScalars.prefix(48))+"-"+String(UUID().uuidString.prefix(12))+"."+ext
        saved.format = ext.uppercased()
        saved.link = ""
        saved.cover = ""
        let dest = file(saved)
        do {
            if source == nil { try fm.moveItem(at:input,to:dest) }
            else { try fm.copyItem(at:input,to:dest) }
            progress("校验音频")
            let asset = AVURLAsset(url:dest)
            let duration = try await asset.load(.duration).seconds
            let audio = try await asset.loadTracks(withMediaType:.audio)
            let video = try await asset.loadTracks(withMediaType:.video)
            guard duration.isFinite, duration >= 1, !audio.isEmpty, video.isEmpty else { throw URLError(.cannotDecodeContentData) }
            if t.duration >= 30 && duration < Double(t.duration)*0.8 { throw URLError(.dataLengthExceedsMaximum) }
            saved.duration = Int(duration)
            var art: UIImage?
            var words = ""
            if let source {
                saved.title = source.deletingPathExtension().lastPathComponent
                if let metadata = try? await asset.load(.commonMetadata) {
                    for item in metadata {
                        if item.commonKey == .commonKeyTitle, let s = try? await item.load(.stringValue) { saved.title = s }
                        if item.commonKey == .commonKeyArtist, let s = try? await item.load(.stringValue) { saved.artist = s }
                        if item.commonKey == .commonKeyArtwork, let data = try? await item.load(.dataValue) { art = thumbnail(data) }
                    }
                }
                if let lrc {
                    let access = lrc.startAccessingSecurityScopedResource()
                    defer { if access { lrc.stopAccessingSecurityScopedResource() } }
                    if let size = try? lrc.resourceValues(forKeys:[.fileSizeKey]).fileSize, size < 1024*1024 {
                        words = (try? String(contentsOf:lrc,encoding:.utf8)) ?? ""
                    }
                }
            } else {
                art = await cover(t)
                words = await lyrics(t)
            }
            try Task.checkCancellation()
            if let jpg = art?.jpegData(compressionQuality:0.85) { try jpg.write(to:file(saved,"jpg")) }
            if !words.isEmpty { try Data(words.utf8).write(to:file(saved,"lrc")) }
            try JSONEncoder().encode(saved).write(to:file(saved,"json"),options:.atomic)
            return saved
        } catch {
            remove(saved)
            throw error
        }
    }
}
