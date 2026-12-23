import Foundation

struct MusicSite: Decodable, Identifiable {
    let id: String
    let name: String
    let url: URL
    let hosts: [String]
    let ios: Registration?
    var webKey: String { "lastWebLogin." + id }
    var redirect: String { "com.ruic.musicdock://oauth/" + id }

    static let sharedHosts = ["open.weixin.qq.com","graph.qq.com","ptlogin2.qq.com","oauth.weibo.com"]
    static func load(_ data: Data) throws -> [MusicSite] {
        let sites = try JSONDecoder().decode([MusicSite].self,from:data)
        guard Set(sites.map(\.id)).count == sites.count, sites.allSatisfy({
            $0.id.range(of:"^[a-z0-9]+$", options:.regularExpression) != nil && $0.permits($0.url)
        }) else { throw URLError(.badURL) }
        return sites
    }
    static let all: [MusicSite] = {
        guard let file = Bundle.main.url(forResource:"accounts",withExtension:"json"),
              let sites = try? load(Data(contentsOf:file)) else { return [] }
        return sites
    }()
    func permits(_ u: URL) -> Bool {
        guard u.scheme == "https", u.user == nil, u.password == nil, u.port == nil,
              let host = u.host?.lowercased(), !host.isEmpty,
              let parts = URLComponents(url:u,resolvingAgainstBaseURL:false),
              parts.percentEncodedHost?.lowercased() == host else { return false }
        return (hosts + Self.sharedHosts).contains { host == $0 || host.hasSuffix("."+$0) }
    }
    var registration: Registration? {
        guard let r = ios, !r.clientID.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty,
              [r.authorize,r.token].allSatisfy({ permits($0) && $0.query == nil && $0.fragment == nil }) else { return nil }
        return r
    }

    struct Registration: Decodable {
        let clientID: String
        let authorize: URL
        let token: URL
        let scope: String?
    }
    struct Pending: Codable {
        let state: String
        let verifier: String
        let client: String
        let start: Date
    }
    struct Grant: Codable {
        let access: String
        let expires: Date
        let client: String
        init(_ data: Data, client: String, now: Date = Date()) throws {
            guard data.count <= 65536,
                  let obj = try JSONSerialization.jsonObject(with:data) as? [String:Any],
                  obj["error"] == nil, (obj["token_type"] as? String)?.lowercased() == "bearer",
                  let token = obj["access_token"] as? String,
                  !token.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty,
                  let raw = obj["expires_in"], let seconds = Int(String(describing:raw)),
                  (1...31536000).contains(seconds) else { throw URLError(.cannotParseResponse) }
            self.access = token
            self.expires = now.addingTimeInterval(TimeInterval(seconds))
            self.client = client
        }
    }

    static func form(_ fields: [(String,String)]) -> String {
        let safe = CharacterSet(charactersIn:"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~")
        return fields.map { $0.0+"="+($0.1.addingPercentEncoding(withAllowedCharacters:safe) ?? "") }.joined(separator:"&")
    }
    func request(_ p: Pending, challenge: String) -> URL? {
        guard let r = registration, p.client == r.clientID else { return nil }
        var fields = [("client_id",p.client),("response_type","code"),("redirect_uri",redirect),
                      ("state",p.state),("code_challenge_method","S256"),("code_challenge",challenge)]
        if let scope = r.scope, !scope.isEmpty { fields.append(("scope",scope)) }
        return URL(string:r.authorize.absoluteString+"?"+Self.form(fields))
    }
    enum Reply: Equatable { case invalid, cancelled, approved(String) }
    func reply(_ url: URL, pending p: Pending, now: Date = Date()) -> Reply {
        let age = now.timeIntervalSince(p.start)
        guard (0..<600).contains(age), registration?.clientID == p.client,
              url.absoluteString.count <= 8192, url.absoluteString.hasPrefix(redirect+"?"),
              url.fragment == nil, let parts = URLComponents(url:url,resolvingAgainstBaseURL:false),
              let query = parts.queryItems, !p.state.isEmpty,
              query.filter({$0.name == "state"}) == [URLQueryItem(name:"state",value:p.state)] else { return .invalid }
        let values = query.filter { $0.name == "code" }
        if values.count > 1 { return .invalid }
        guard !query.contains(where:{$0.name == "error"}), let code = values.first?.value, !code.isEmpty else { return .cancelled }
        return .approved(code)
    }
}
