import Foundation

@main struct CoreTests {
    static func main() throws {
        let text = "[offset:120]\n[00:01.2][00:03:50]海风\n[00:01.20]Wind"
        let lines = Verse.parse(text)
        precondition(lines.map(\.id) == [1080,3380] && lines[0].text == "海风 / Wind")
        let good = ["https://music.163.com/#/my/m/music/playlist?id=123&foo=private",
                    "https://www.kuwo.cn/playlist_detail/123","https://y.qq.com/n/ryqq_v2/playlist/123"]
        for link in good { let result = try API.detect(link); precondition(result.1 == "123") }
        for link in ["https://music.163.com/#/song?id=123","https://y.qq.com.evil/playlist/2","https://x@y.qq.com/playlist/5"] {
            precondition((try? API.detect(link)) == nil)
        }
        let kuw = try API.json(Data(#"{'abslist':[{'SONGNAME':'Don\'t','MUSICRID':'MUSIC_96','ARTIST':'歌手'}]}"#.utf8)) as! Object
        let k = API.parse(1,kuw.rows("abslist"),false)
        precondition(k.first?.title == "Don't" && k.first?.sid == "96")
        let net: Object = ["id":58,"name":"潮汐","artists":[["name":"甲"],["name":"乙"]],"duration":61200]
        let n = API.parse(0,[net,net],false)
        precondition(n.count == 1 && n[0].duration == 61 && n[0].artist == "甲 / 乙")
        let cc: Object = ["upload_id":1,"files":[["file_name":"a.mp3","download_url":"https://example.org/1"],["file_name":"b.flac","download_url":"https://example.org/2"]]]
        precondition(API.parse(4,[cc],true)[0].format == "FLAC")
        precondition(API.parse(4,[cc],false)[0].format == "MP3")
        precondition((try? API.url("file:///downloads/test.mp3")) == nil)
        let data = try Data(contentsOf:URL(fileURLWithPath:"../shared/accounts.json"))
        let sites = try MusicSite.load(data)
        precondition(sites.count == 5)
        for s in sites {
            precondition(s.permits(s.url))
            for bad in ["http://music.163.com/","https://music.163.com.example.org/","https://user@music.163.com","file:///tmp/","https://evil.org/"] {
                precondition(!s.permits(URL(string:bad)!))
            }
        }
        let fixture = #"[{"id":"test","name":"Example","url":"https://example.org/","hosts":["example.org"],"ios":{"clientID":"fixture","authorize":"https://example.org/authorize","token":"https://example.org/token","scope":"one two"}}]"#
        let site = try MusicSite.load(Data(fixture.utf8))[0]
        let now = Date()
        let pending = MusicSite.Pending(state:"abc",verifier:"fixture",client:"fixture",start:now)
        precondition(site.request(pending,challenge:"cc")?.absoluteString.contains("scope=one%20two") == true)
        func response(_ path: String, delay: Double = 1) -> MusicSite.Reply {
            site.reply(URL(string:site.redirect+path)!,pending:pending,now:now.addingTimeInterval(delay))
        }
        precondition(response("?state=abc&code=a%2Bb") == .approved("a+b"))
        precondition(response("?error=access_denied&state=abc") == .cancelled)
        for path in ["?state=wrong&code=x","?state=abc&code=a&code=b","?state=abc&state=abc&code=x","?code=x","/x?state=abc&code=x","?state=abc&code=x#z"] {
            precondition(response(path) == .invalid)
        }
        precondition(response("?state=abc&code=x",delay:601) == .invalid)
        let goodGrant = Data(#"{"access_token":"unit-test","token_type":"Bearer","expires_in":900}"#.utf8)
        let grant = try MusicSite.Grant(goodGrant,client:"fixture",now:now)
        precondition(grant.expires.timeIntervalSince(now) == 900)
        precondition((try? MusicSite.Grant(Data("{}".utf8),client:"fixture")) == nil)
        print("MusicDock Swift core and account tests passed")
    }
}
