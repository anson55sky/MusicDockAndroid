use crate::*;
use rusqlite::{Connection, Row, params};
use sources::Track;

pub struct Db {
    db: Connection,
    music: PathBuf,
}
fn field(row: &Row, k: &str) -> String {
    row.get::<_, String>(k).unwrap_or_default()
}
fn row_item(row: &Row) -> rusqlite::Result<V> {
    let path = field(row, "path");
    let artists: V = serde_json::from_str(&field(row, "artists")).unwrap_or(json!([]));
    let mut v = json!({"artists":artists,"artist_text":sources::list(&artists).iter().map(s).collect::<Vec<_>>().join(" / "),"exists":Path::new(&path).is_file(),"lyrics":row.get::<_,i64>("lyrics").unwrap_or(0)!=0});
    for key in [
        "uid",
        "title",
        "album",
        "path",
        "source",
        "source_id",
        "quality",
        "ext",
        "cover_url",
        "created_at",
        "provider",
    ] {
        v[key] = json!(field(row, key));
    }
    for key in ["id", "size", "duration"] {
        v[key] = json!(row.get::<_, i64>(key).unwrap_or(0));
    }
    Ok(v)
}
pub fn home_dir() -> PathBuf {
    if let Some(home) = std::env::var_os("HOME").filter(|v| !v.is_empty()) {
        return PathBuf::from(home);
    }
    #[cfg(windows)]
    {
        if let Some(profile) = std::env::var_os("USERPROFILE").filter(|v| !v.is_empty()) {
            return PathBuf::from(profile);
        }
        if let (Some(drive), Some(path)) =
            (std::env::var_os("HOMEDRIVE"), std::env::var_os("HOMEPATH"))
        {
            let mut combined = drive.to_string_lossy().into_owned();
            combined.push_str(&path.to_string_lossy());
            return PathBuf::from(combined);
        }
    }
    PathBuf::new()
}
pub fn expand(p: &str) -> PathBuf {
    let home = home_dir();
    if p == "~" {
        home
    } else if let Some(suffix) = p.strip_prefix("~/").or_else(|| {
        if cfg!(windows) {
            p.strip_prefix("~\\")
        } else {
            None
        }
    }) {
        home.join(suffix)
    } else {
        PathBuf::from(p)
    }
}
impl Db {
    pub fn open() -> Result<Self> {
        let path = expand(&std::env::var("SHIYIN_HOME").unwrap_or("~/.shiyin".into()));
        let music =
            expand(&std::env::var("MUSICDOCK_MUSIC_DIR").unwrap_or("~/Music/拾音".into()));
        fs::create_dir_all(&path)?;
        Self::at(&path.join("library.db"), music)
    }
    pub fn at(path: &Path, music: PathBuf) -> Result<Self> {
        let db = Connection::open(path)?;
        db.busy_timeout(Duration::from_secs(10))?;
        db.execute_batch(include_str!("schema.sql"))?;
        for (key, value) in [
            ("save_dir", music.to_str().ok_or("下载目录编码无效")?),
            ("concurrency", "2"),
            ("mirror_enabled", "1"),
            ("quality_pref", "lossless"),
        ] {
            db.execute(
                "INSERT OR IGNORE INTO settings(key,value) VALUES(?,?)",
                [key, value],
            )?;
        }
        Ok(Self { db, music })
    }
    pub fn settings(&self) -> Result<V> {
        let read = |key: &str| {
            self.db
                .query_row("SELECT value FROM settings WHERE key=?", [key], |r| {
                    r.get::<_, String>(0)
                })
        };
        Ok(
            json!({"save_dir":read("save_dir")?,"concurrency":read("concurrency")?.parse::<usize>().unwrap_or(2).clamp(1,4),
            "mirror_enabled":read("mirror_enabled")?=="1","quality_pref":read("quality_pref")?,
            "music_dir":self.music,"version":env!("CARGO_PKG_VERSION")}),
        )
    }
    pub fn update(&mut self, values: &V) -> Result<V> {
        let tx = self.db.transaction()?;
        for key in ["concurrency", "quality_pref", "mirror_enabled", "save_dir"] {
            let v = &values[key];
            if v.is_null() {
                continue;
            }
            let new = match key {
                "save_dir" => {
                    let dir = expand(s(v));
                    if !dir.is_absolute() {
                        return Err("请填写绝对路径".into());
                    }
                    fs::create_dir_all(&dir)?;
                    let probe = dir.join(format!(".musicdock-check-{}", random()));
                    fs::File::create_new(&probe)?;
                    fs::remove_file(probe)?;
                    dir.to_string_lossy().into_owned()
                }
                "concurrency" if matches!(v.as_u64(), Some(1..=4)) => v.to_string(),
                "quality_pref" if matches!(s(v), "standard" | "best" | "lossless") => s(v).into(),
                "mirror_enabled" if v.is_boolean() => {
                    if v == true {
                        "1".into()
                    } else {
                        "0".into()
                    }
                }
                _ => return Err("无效设置".into()),
            };
            tx.execute("UPDATE settings SET value=? WHERE key=?", params![new, key])?;
        }
        tx.commit()?;
        let mut out = self.settings()?;
        out["restart_required"] = json!(!values["concurrency"].is_null());
        Ok(out)
    }
    pub fn stats(&self) -> Result<V> {
        Ok(self.db.query_row(
            "SELECT COUNT(*), COALESCE(SUM(size),0) FROM downloads",
            [],
            |r| Ok(json!({"count":r.get::<_,i64>(0)?,"size":r.get::<_,i64>(1)?})),
        )?)
    }
    pub fn library(&self, query: &str, limit: usize) -> Result<V> {
        let mut st=self.db.prepare("SELECT * FROM downloads WHERE title LIKE ?1 OR artists LIKE ?1 OR album LIKE ?1 ORDER BY datetime(created_at) DESC,id DESC LIMIT ?2")?;
        let rows = st
            .query_map(
                params![format!("%{query}%"), limit.clamp(1, 1000)],
                row_item,
            )?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(json!({"items":rows,"stats":self.stats()?}))
    }
    pub fn item(&self, id: i64) -> Result<V> {
        Ok(self
            .db
            .query_row("SELECT * FROM downloads WHERE id=?", [id], row_item)?)
    }
    pub fn delete(&self, id: i64, files: bool) -> Result<V> {
        let item = self.item(id)?;
        let path = Path::new(s(&item["path"]));
        if files && path.is_file() && media::audio_mime(path).is_some() {
            fs::remove_file(path)?;
            for ext in ["lrc", "jpg", "jpeg", "png", "webp", "gif"] {
                let _ = fs::remove_file(path.with_extension(ext));
            }
        }
        self.db.execute("DELETE FROM downloads WHERE id=?", [id])?;
        Ok(json!({"deleted":id}))
    }
    pub fn add(&self, t: &V, target: &sources::Target, path: &Path, lrc: bool) -> Result<V> {
        self.db.execute("INSERT INTO downloads (uid,source,source_id,title,artists,album,quality,ext,path,size,duration,cover_url,provider,lyrics,created_at)
          VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,strftime('%Y-%m-%dT%H:%M:%S','now','localtime'))",params![
            s(&t["uid"]),s(&t["source"]),s(&t["source_id"]),s(&t["title"]),t["artists"].to_string(),s(&t["album"]),
            target.quality,target.ext,path.to_string_lossy(),path.metadata()?.len(),t["duration"].as_i64().unwrap_or(0),s(&t["cover_url"]),target.provider,lrc])?;
        self.item(self.db.last_insert_rowid())
    }

    // 使用 SQLite 临时表和有上限的页缓存。保留原有一小时有效期，退出时由 SQLite 删除。
    pub fn remember(&mut self, rows: Vec<Track>) -> Result<V> {
        let tx = self.db.transaction()?;
        let mut out = Vec::with_capacity(rows.len());
        tx.execute("DELETE FROM tracks WHERE expires<unixepoch()", [])?;
        {
            let mut st =
                tx.prepare("INSERT OR REPLACE INTO tracks VALUES(?,?,?,unixepoch()+3600)")?;
            for Track(v, extra) in rows {
                st.execute(params![s(&v["uid"]), v.to_string(), extra.to_string()])?;
                out.push(v);
            }
        }
        tx.commit()?;
        Ok(V::Array(out))
    }
    pub fn track(&self, uid: &str) -> Result<Track> {
        let (a, b): (String, String) = self
            .db
            .query_row(
                "SELECT data,extra FROM tracks WHERE uid=? AND expires>=unixepoch()",
                [uid],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .map_err(|_| "搜索结果已过期，请重新搜索")?;
        Ok(Track(serde_json::from_str(&a)?, serde_json::from_str(&b)?))
    }
    pub fn lyrics(&self, uid: &str) -> Option<V> {
        let text: String = self
            .db
            .query_row(
                "SELECT data FROM lines WHERE uid=? AND expires>=unixepoch()",
                [uid],
                |r| r.get(0),
            )
            .ok()?;
        serde_json::from_str(&text).ok()
    }
    pub fn save_lyrics(&self, uid: &str, v: &V) {
        let _ = self
            .db
            .execute("DELETE FROM lines WHERE expires<unixepoch()", []);
        let _ = self.db.execute(
            "INSERT OR REPLACE INTO lines VALUES(?,?,unixepoch()+21600)",
            params![uid, v.to_string()],
        );
    }
}
