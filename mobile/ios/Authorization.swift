import SwiftUI
import Security
import CryptoKit

// A grant is only accepted from a registered provider's HTTPS token service.
private final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
private enum Vault {
    private static func query(_ name: String) -> [String:Any] {
        [kSecClass as String:kSecClassGenericPassword,
         kSecAttrService as String:"com.ruic.musicdock.oauth.v1",
         kSecAttrAccount as String:name]
    }
    static func read<T:Decodable>(_ name: String) -> T? {
        var q = query(name)
        q[kSecReturnData as String] = true
        var item: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary,&item) == errSecSuccess, let data = item as? Data else { return nil }
        return try? JSONDecoder().decode(T.self,from:data)
    }
    static func write<T:Encodable>(_ name: String, _ value: T) throws {
        let q = query(name)
        let payload: [String:Any] = [kSecValueData as String:try JSONEncoder().encode(value),
                                     kSecAttrAccessible as String:kSecAttrAccessibleWhenUnlockedThisDeviceOnly]
        let code = SecItemUpdate(q as CFDictionary,payload as CFDictionary)
        if code == errSecItemNotFound {
            guard SecItemAdd(q.merging(payload) { _,new in new } as CFDictionary,nil) == errSecSuccess else { throw URLError(.cannotCreateFile) }
        } else if code != errSecSuccess { throw URLError(.cannotWriteToFile) }
    }
    static func remove(_ name: String) throws {
        let code = SecItemDelete(query(name) as CFDictionary)
        if code != errSecSuccess && code != errSecItemNotFound { throw URLError(.cannotRemoveFile) }
    }
}

@MainActor
final class Authorization: ObservableObject {
    @Published var message: String?
    @Published private(set) var version = 0
    private var running = [String:UUID]()

    func status(_ site: MusicSite) -> String? {
        guard let r = site.registration, let grant: MusicSite.Grant = Vault.read("grant."+site.id) else { return nil }
        return grant.expires > Date() && grant.client == r.clientID ? "已授权音乐坞" : "授权已过期，请重新授权"
    }
    func remove(_ site: MusicSite) {
        running[site.id] = nil
        do {
            try Vault.remove("grant."+site.id)
            try Vault.remove("pending."+site.id)
            version += 1
        } catch { message = "无法移除授权，请解锁设备后重试" }
    }
    private func base64(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of:"+",with:"-")
            .replacingOccurrences(of:"/",with:"_").replacingOccurrences(of:"=",with:"")
    }
    private func random() throws -> String {
        var bytes = [UInt8](repeating:0,count:32)
        guard SecRandomCopyBytes(kSecRandomDefault,bytes.count,&bytes) == errSecSuccess else { throw URLError(.unknown) }
        return base64(Data(bytes))
    }

    func openOfficial(_ url: URL) async -> Bool {
        let app = UIApplication.shared
        if await app.open(url,options:[.universalLinksOnly:true]) { return true }
        return await app.open(url,options:[:])
    }
    func begin(_ site: MusicSite) async {
        guard let r = site.registration else { return }
        running[site.id] = nil
        do {
            let p = try MusicSite.Pending(state:random(),verifier:random(),client:r.clientID,start:Date())
            let challenge = base64(Data(SHA256.hash(data:Data(p.verifier.utf8))))
            guard let uri = site.request(p,challenge:challenge) else { throw URLError(.badURL) }
            try Vault.write("pending."+site.id,p)
            if !(await openOfficial(uri)) {
                try Vault.remove("pending."+site.id)
                message = "找不到支持授权的应用或浏览器"
            }
        } catch { message = "无法安全保存授权请求" }
    }
    func receive(_ url: URL) async {
        guard let site = MusicSite.all.first(where:{url.absoluteString.hasPrefix($0.redirect+"?")}),
              let r = site.registration,
              let p: MusicSite.Pending = Vault.read("pending."+site.id) else { return }
        let response = site.reply(url,pending:p)
        guard response != .invalid else { return }
        do { try Vault.remove("pending."+site.id) } catch { message = "授权请求无法确认"; return }
        guard case let .approved(code) = response else { message = "授权已取消"; return }
        let mark = UUID()
        running[site.id] = mark
        defer { if running[site.id] == mark { running[site.id] = nil } }
        var request = URLRequest(url:r.token,cachePolicy:.reloadIgnoringLocalCacheData,timeoutInterval:15)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded",forHTTPHeaderField:"Content-Type")
        request.setValue("application/json",forHTTPHeaderField:"Accept")
        request.httpBody = Data(MusicSite.form([("grant_type","authorization_code"),("client_id",r.clientID),
            ("redirect_uri",site.redirect),("code",code),("code_verifier",p.verifier)]).utf8)
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.urlCache = nil
        let session = URLSession(configuration:config,delegate:NoRedirect(),delegateQueue:nil)
        defer { session.finishTasksAndInvalidate() }
        do {
            let (bytes,reply) = try await session.bytes(for:request)
            guard (reply as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.badServerResponse) }
            var data = Data()
            for try await byte in bytes {
                if data.count >= 65536 { throw URLError(.dataLengthExceedsMaximum) }
                data.append(byte)
            }
            let grant = try MusicSite.Grant(data,client:r.clientID)
            guard running[site.id] == mark else { return }
            try Vault.write("grant."+site.id,grant)
            version += 1
            message = site.name+"已授权"
        } catch {
            if running[site.id] == mark { message = "未获得有效授权或未能安全保存，请重试" }
        }
    }
}
