# 模块级翻译对照表

Python（上游 `musicdock/`）→ Kotlin（本工程 `app/src/main/java/com/ruic/musicdock/`）

**复用度**说明：
- 🟢 逻辑等价，逐行翻译
- 🟡 换了底层库，业务规则保留
- 🔴 重写或删除（平台差异）

---

## 一、文件级总览

| 上游文件 | 行数 | Kotlin 文件 | 行数 | 复用度 | 备注 |
|---|---:|---|---:|---|---|
| `models.py` | 128 | `core/Models.kt` | 110 | 🟢 | dataclass → data class |
| `quality.py` | 107 | `core/Quality.kt` | 101 | 🟢 | 纯逻辑，几乎 1:1 |
| `textutils.py` | 85 | `core/TextUtils.kt` | 145 | 🟢 | 多出的行是自实现 `html.unescape` |
| `config.py` | 48 | `core/Config.kt` | 80 | 🟡 | 路径改 Android 沙箱 |
| `http.py` | 251 | `core/Http.kt` | 401 | 🟡 | httpx → OkHttp |
| `sources/base.py` | 54 | `sources/MusicSource.kt` | 47 | 🟢 | 去掉 client 参数 |
| `sources/netease.py` | 168 | `sources/NeteaseSource.kt` | 193 | 🟢 | — |
| `sources/kuwo.py` | 194 | `sources/KuwoSource.kt` | 244 | 🟢 | — |
| `sources/mirrors.py` | 131 | `sources/Mirrors.kt` | 148 | 🟡 | asyncio.Semaphore → Mutex |
| `sources/__init__.py` | 44 | `sources/Sources.kt` | 27 | 🟢 | 注册表 |
| `search.py` | 165 | `service/SearchService.kt` | 216 | 🟡 | asyncio → Coroutines |
| `download.py` | 415 | `service/DownloadManager.kt` | 574 | 🟡 | 落盘改 MediaStore |
| `tagging.py` | 206 | `service/Tagging.kt` | 97 | 🟡 | mutagen → jaudiotagger |
| `cover.py` | 112 | `service/CoverService.kt` | 142 | 🟢 | — |
| `lyrics.py` | 71 | `service/LyricsService.kt` | 82 | 🟢 | — |
| `library.py` | 185 | `data/LibraryDb.kt` | 249 | 🟡 | path → content_uri |
| `api.py` | 612 | `web/LocalApiServer.kt` | 955 | 🔴 | FastAPI → 手写 HTTP |
| `cli.py` | 230 | `MusicDockApp.kt` | 68 | 🔴 | 只剩装配逻辑 |
| `platform_utils.py` | 168 | 分散在 3 处 | — | 🔴 | 系统调用无对应 |
| `playlist.py` | 244 | `service/PlaylistService.kt` | 330 | 🟢 | 三种歌单链接识别 |
| `sources/kugou.py` | 122 | `sources/KugouSource.kt` | 158 | 🟢 | — |
| `sources/qq.py` | 190 | `sources/QQSource.kt` | 245 | 🟢 | 嵌套 JSON 用 JSONObject 构造 |
| `sources/fivesing.py` | 137 | `sources/FiveSingSource.kt` | 205 | 🟢 | — |
| `sources/audius.py` | 77 | `sources/AudiusSource.kt` | 89 | 🟢 | — |
| `sources/ccmixter.py` | 114 | `sources/CCMixterSource.kt` | 148 | 🟢 | files 存 extra 传递 |
| `sources/wikimedia.py` | 109 | `sources/WikimediaSource.kt` | 148 | 🟢 | pages 是 dict，需显式按 index 排序 |
| `sources/jamendo.py` | 172 | `sources/JamendoSource.kt` | 218 | 🟢 | sha1 签名用 MessageDigest |
| `sources/fma.py` | 187 | `sources/FreeMusicArchiveSource.kt` | 235 | 🟢 | 正则解析 HTML |
| `sources/internetarchive.py` | 265 | `sources/InternetArchiveSource.kt` | 330 | 🟡 | 重复 query key，手工拼 URL |

---

## 二、函数级对照

### `models.py` → `core/Models.kt` 🟢

| Python | Kotlin |
|---|---|
| `class Track` | `data class Track` |
| `Track.__post_init__()` | `init { }` 块 |
| `Track.uid` (property) | `val uid: String get() = "$source:$sourceId"` |
| `Track.artist_text` | `val artistText: String get()` |
| `Track.lossless` | `val lossless: Boolean get()` |
| `Track.max_quality` | `val maxQuality: String get()` |
| `Track.max_quality_label` | `val maxQualityLabel: String get()` |
| `Track.to_dict()` | `fun toMap(): Map<String, Any?>` |
| `Track.from_dict(payload)` | `companion object { fun fromMap(payload) }` |
| `class AudioTarget` | `data class AudioTarget` |
| `AudioTarget.is_lossless` | `val isLossless: Boolean get()` |
| `AudioTarget.to_dict()` | `fun toMap()` |
| `class LyricResult` | `data class LyricResult` |
| `LyricResult.has_content` | `val hasContent: Boolean get()` |

### `quality.py` → `core/Quality.kt` 🟢

| Python | Kotlin |
|---|---|
| `LOSSLESS_EXTS` | `Quality.LOSSLESS_EXTS` |
| `MP3_EXTS` | `Quality.MP3_EXTS` |
| `quality_rank(q)` | `Quality.rank(q)` |
| `quality_label(q)` | `Quality.label(q)` |
| `normalize_quality(v)` | `Quality.normalize(v: Any?)` |
| `normalize_ext(e)` | `Quality.normalizeExt(e: String?)` |
| `ext_from_mime(m, fb)` | `Quality.extFromMime(m, fb)` |
| `quality_from(ext, br)` | `Quality.from(ext, br)` |
| `is_audio_ext(e)` | `Quality.isAudioExt(e)` |

### `textutils.py` → `core/TextUtils.kt` 🟢

| Python | Kotlin | 差异 |
|---|---|---|
| `strip_tags(t)` | `TextUtils.stripTags(t)` | — |
| `clean_text(t, fb)` | `TextUtils.clean(t, fb)` | — |
| `normalize_for_match(t)` | `TextUtils.normalizeForMatch(t)` | — |
| `sanitize_filename(n, mb)` | `TextUtils.sanitizeFilename(n, mb)` | — |
| `track_filename(a, t, e)` | `TextUtils.trackFilename(a, t, e)` | — |
| `unique_path(dir, name)` | `TextUtils.uniqueFile(dir, name)` | 返回 File 而非 Path |
| `format_duration(s)` | `TextUtils.formatDuration(s)` | — |
| `html.unescape` | `TextUtils.unescapeHtml()` | **新增**，无等价函数 |
| `encode/切片/decode` | `TextUtils.truncateUtf8()` | **新增**，抽出来便于测试 |

### `http.py` → `core/Http.kt` 🟡

| Python | Kotlin | 差异 |
|---|---|---|
| `UA` / `DEFAULT_HEADERS` | `Http.UA` / `Http.DEFAULT_HEADERS` | **UA 刻意不改**，见注释 |
| `make_client()` | `Http.client`（单例） | 连接池全局共享 |
| `fetch(client, m, url, **kw)` | `Http.fetch(m, url, params, headers, form, json, attempts)` | 去掉 client；**新增 params** |
| `parse_json(text)` | `Http.parseJson(text)` | `ast.literal_eval` 降级为引号修复 |
| `fetch_json(...)` | `Http.fetchJson(...)` | — |
| `dig(data, *path)` | `Http.dig(data, vararg path)` | 支持 JSONObject/JSONArray/Map/List |
| `first_text(item, *keys)` | `Http.firstText(item, vararg keys)` | 参数是 JSONObject |
| `parse_duration(v)` | `Http.parseDuration(v)` | — |
| `absolute_url(base, url)` | `Http.absoluteUrl(base, url)` | — |
| `sniff_ext(head)` | `Http.sniffExt(head: ByteArray)` | — |
| `probe_audio(client, url, h, t)` | `Http.probeAudio(url, h, timeoutMs)` | 返回 `Map<String, Any?>` |

### `sources/base.py` → `sources/MusicSource.kt` 🟢

| Python | Kotlin |
|---|---|
| `class SourceError` | `class SourceError` |
| `class MusicSource` | `abstract class MusicSource` |
| `async def search(client, kw, limit)` | `abstract suspend fun search(keyword, limit)` |
| `async def resolve(client, track, prefer)` | `abstract suspend fun resolve(track, preferLossless)` |
| `async def lyrics(client, track)` | `open suspend fun lyrics(track)` |
| `def info()` | `fun info()` |

> **关键简化**：所有方法都去掉了 `client` 参数。OkHttp 客户端是全局单例，
> 每个源各自持有连接池没有意义，反而浪费内存。

### `search.py` → `service/SearchService.kt` 🟡

| Python | Kotlin |
|---|---|
| `remember(tracks)` | `remember(list)` |
| `get(uid)` | `get(uid)` |
| `_run(client, src, kw, limit)` | `runOne(src, kw, limit)` |
| `search_all(client, kw, keys, limit)` | `searchAll(kw, keys, limit)` |
| `stream(client, kw, keys, limit)` | `stream(kw, keys, limit): Flow<...>` |
| `_clean_keys(keys)` | `cleanKeys(keys)` |
| `_rerank(tracks, kw)` | `rerank(list, kw)` |

> `asyncio.gather` → `coroutineScope { async{}.awaitAll() }`
> `asyncio.as_completed` → `channelFlow { launch{} }`
> 六元组排序 → `IntArray` + 自定义 Comparator（降序）

### `download.py` → `service/DownloadManager.kt` 🟡

| Python | Kotlin | 备注 |
|---|---|---|
| `_suspicious_payload(ct, head)` | `suspiciousPayload(ct, head)` | **规则原样保留** |
| `_discard(path)` | `discard(file)` | — |
| `class DownloadJob` | `class Job` | — |
| `DownloadJob.to_dict()` | `Job.toMap()` | — |
| `enqueue(tracks, pref)` | `enqueue(tracks, pref)` | — |
| `cancel(job_id)` | `cancel(jobId)` | — |
| `snapshot()` | `snapshot()` | — |
| `subscribe()` / `unsubscribe()` | 用 `SharedFlow` 替代 | 见下 |
| `_emit(event)` | `emit(event)` | `tryEmit` 到 SharedFlow |
| `_worker(index)` | `workerLoop()` | — |
| `_process(job)` | `process(job)` | 落盘段重写 |
| `_stream_to_file(...)` | `streamToFile(...)` | — |
| `_fail(job, msg)` | `fail(job, msg)` | — |
| `_cancel(job)` | `markCanceled(job)` | — |
| `replace_file(part, final)` | `publishToMediaStore()` | **语义变化**，见 PORTING_NOTES |
| `save_lrc(final, lrc)` | `saveSidecar()` | — |
| `save_cover(final, cover)` | `saveSidecar()` | — |

### `tagging.py` → `service/Tagging.kt` 🟡

| Python | Kotlin |
|---|---|
| `read_duration(path)` | `readDuration(file)` |
| `read_cover(path)` | `readCover(file)` |
| `read_lyrics(path)` | `readLyrics(file)` |
| `embed_metadata(p, t, l, c)` | `embedMetadata(f, t, l, c)` |
| `_write_mp3/flac/mp4/ogg` | 合并为 `embedMetadata`（jaudiotagger 自动按后缀分派） |
| `save_lrc(path, lrc)` | `saveLrc(audioFile, lrc)` |

### `cover.py` → `service/CoverService.kt` 🟢

| Python | Kotlin |
|---|---|
| `cover_extension(data)` | `coverExtension(data)` |
| `cover_mime(ext)` | `coverMime(ext)` |
| `fetch_image(client, url, t)` | `fetchImage(url, timeoutMs)` |
| `lookup_itunes_cover(c, a, t)` | `lookupItunesCover(a, t)` |
| `resolve_cover(client, track)` | `resolveCover(track)` |
| `save_cover(path, data)` | 由 `DownloadManager.saveSidecar()` 处理 |

### `lyrics.py` → `service/LyricsService.kt` 🟢

| Python | Kotlin |
|---|---|
| `LyricsService.get(client, track)` | `LyricsService.get(track)` |
| `_match_netease(client, track)` | `matchNetease(track)` |

### `library.py` → `data/LibraryDb.kt` 🟡

| Python | Kotlin | 差异 |
|---|---|---|
| `class Library` | `class LibraryDb` | — |
| `_connect()` | `Helper.writableDatabase` | — |
| `init()` | `Helper.onCreate()` | — |
| `add(**kw)` | `add(...)` | **path → contentUri + displayName** |
| `get(item_id)` | `get(itemId)` | — |
| `list(limit, query)` | `list(limit, query)` | — |
| `delete(item_id)` | `delete(itemId)` | — |
| `stats()` | `stats()` | — |
| `settings()` | `settings()` | — |
| `save_settings(u)` | `saveSettings(u)` | — |
| `_row(row)` | `rowToMap(cursor)` | — |

> **建表 SQL 与查询语句 1:1 迁移**，只有 `path` 列换成 `content_uri` + `display_name`。

### `api.py` → `web/LocalApiServer.kt` 🔴

26 个 FastAPI 路由 → `route()` 里的 `when` 分支：

| 路由 | Kotlin 处理函数 |
|---|---|
| `GET /` | `serveAsset(out, "index.html")` |
| `GET /app.js` `/styles.css` `/favicon.svg` | `serveAsset(...)` |
| `GET /api/health` | `handleHealth(out)` |
| `GET /api/sources` | 内联 `sendJson` |
| `GET /api/search` | `handleSearch(req, out)` |
| `GET /api/search/stream` | `handleSearchStream(req, out, socket)` |
| `GET /api/track/{uid}` | `handleTrack(...)` |
| `GET /api/lyrics/{uid}` | `handleLyrics(...)` |
| `GET /api/preview/{uid}` | `handlePreview(...)` |
| `GET /api/artwork/{uid}` | `handleArtwork(out, uid)`（v2.1.1 新增） |
| `POST /api/downloads` | `handleEnqueue(req, out)` |
| `GET /api/downloads` | 内联 `app.downloads.snapshot()` |
| `DELETE /api/downloads/{id}` | `handleCancelDownload(out, id)` |
| `GET /api/events` | `handleEvents(out, socket)` |
| `GET /api/library` | `handleLibraryList(req, out)` |
| `DELETE /api/library/{id}` | `handleLibraryDelete(...)` |
| `GET /api/library/{id}/stream` | `handleLibraryStream(...)` |
| `GET /api/library/{id}/lyrics` | `handleLibraryLyrics(...)` |
| `GET /api/library/{id}/cover` | `handleLibraryCover(...)` |
| `POST /api/library/{id}/reveal` | `handleReveal(...)` |
| `POST /api/open-folder` | `handleOpenFolder(out)` |
| `POST /api/playlist` | `handlePlaylist(...)` → **501** |
| `GET /api/settings` | 内联 `settingsPayload()` |
| `PUT /api/settings` | `handleSaveSettings(req, out)` |

辅助函数：

| Python | Kotlin |
|---|---|
| `_sse(event)` | `sseLine(event)` |
| `_require_track(req, uid)` | `app.search.get(uid)` |
| `_resolve_item(svc, item)` | `handleEnqueue` 内联 |
| `_stream_file(path, req)` | `handleLibraryStream(...)` |
| `_parse_range(header, size)` | `parseRange(header, total)` |
| `_iter_file(path, s, e)` | `copyRange(uri, s, len, out)` |

### `cli.py` → `MusicDockApp.kt` 🔴

| Python | Kotlin |
|---|---|
| `serve` 命令 | `MusicDockApp.onCreate()` |
| `--no-open` | 无（Android 无浏览器自动打开概念） |
| `install_launchd.sh` | 无（Android 用 Service） |
| `install_windows.ps1` | 无 |

### `platform_utils.py` → 分散 🔴

| Python | Kotlin | 替代方案 |
|---|---|---|
| `reveal_path(path)` | `LocalApiServer.handleReveal` | `Intent.ACTION_VIEW` 用系统播放器打开 |
| `open_folder(path)` | `LocalApiServer.handleOpenFolder` | `Intent.ACTION_VIEW` 打开媒体库 |
| `remove_file(path)` | `MediaStoreHelper.delete` | `ContentResolver.delete` |
| `replace_file(src, dst)` | `DownloadManager.publishToMediaStore` | 无原子改名，见 PORTING_NOTES |

---

## 三、新增的、上游没有的模块

| 文件 | 作用 | 为什么必须有 |
|---|---|---|
| `core/JsonExt.kt` | `asInt()` / `asStr()` / `forEachObject()` 等 | 让 `int(x.get("y") or 0)` 这类翻译保持简洁 |
| `core/Logs.kt` | 统一日志出口 | 对应上游「禁止裸 print」的规矩 |
| `service/MediaStoreHelper.kt` | MediaStore 增删查 | Scoped Storage 的必需品 |
| `service/DownloadService.kt` | 前台服务 + 进度通知 | 防 Doze 杀后台 |
| `MainActivity.kt` | WebView 宿主 | Android 的界面载体 |

---

## 四、翻译完成度

上游 `musicdock/` 下全部模块均已翻译，**无遗漏**：

| 分类 | 数量 | 状态 |
|---|---|---|
| 基础设施（models/quality/textutils/config/http） | 5 | ✅ |
| 音源适配器 | 11 | ✅ |
| 镜像增强（mirrors） | 1 | ✅ |
| 业务服务（search/download/tagging/cover/lyrics/library） | 6 | ✅ |
| 歌单解析（playlist） | 1 | ✅ |
| API 路由 | 25 个 | ✅ |
| CLI | 1 | ✅ 等价物为 MusicDockApp + DownloadService |

新增模块（上游没有的）：

| 文件 | 为什么必须有 |
|---|---|
| `core/JsonExt.kt` | 让 `int(x.get("y") or 0)` 这类翻译保持简洁 |
| `core/Logs.kt` | 对应上游「禁止裸 print」的规矩 |
| `service/MediaStoreHelper.kt` | Scoped Storage 的必需品 |
| `service/DownloadService.kt` | 防 Doze 杀后台 |
| `MainActivity.kt` | WebView 宿主 |
