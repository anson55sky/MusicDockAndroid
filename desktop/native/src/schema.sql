PRAGMA journal_mode=WAL;
PRAGMA temp_store=FILE;
PRAGMA temp.cache_size=-512;
CREATE TABLE IF NOT EXISTS downloads (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    uid TEXT NOT NULL,
    source TEXT NOT NULL,
    source_id TEXT NOT NULL,
    title TEXT NOT NULL,
    artists TEXT NOT NULL,
    album TEXT,
    quality TEXT,
    ext TEXT,
    path TEXT NOT NULL UNIQUE,
    size INTEGER DEFAULT 0,
    duration INTEGER DEFAULT 0,
    cover_url TEXT,
    provider TEXT,
    lyrics INTEGER DEFAULT 0,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_downloads_created ON downloads(created_at DESC);
CREATE TABLE IF NOT EXISTS settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TEMP TABLE tracks(uid TEXT PRIMARY KEY,data TEXT,extra TEXT,expires INTEGER);
CREATE INDEX temp.track_expiry ON tracks(expires);
CREATE TEMP TABLE lines(uid TEXT PRIMARY KEY,data TEXT,expires INTEGER);
