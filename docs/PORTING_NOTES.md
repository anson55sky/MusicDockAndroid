# 移植坑点与设计决策

这份文档记录「为什么这么改」，以及**哪些地方看起来能简化但实际不能**。
下次改代码前请先读一遍。

---

## 一、Scoped Storage：改动最大的一块

### 上游怎么做的

```python
save_dir = Path(library.settings()["save_dir"] or MUSIC_DIR)  # ~/Music/MusicDock
final_path = unique_path(save_dir, filename)
part_path = final_path.with_name(f"{final_path.stem}.part{final_path.suffix}")
# 下载到 .part → 校验 → 打标签 → os.replace(part, final)
```

干净利落：一个 `Path` 贯穿始终，原子改名保证「半截文件永不进曲库」。

### Android 上为什么不能照搬

| 限制 | 影响 |
|---|---|
| Android 10+ 禁止直接写公共目录 | `~/Music/...` 这类路径不可写 |
| MediaStore 返回 `content://` URI 而非路径 | 所有 `Path` 操作失效 |
| 没有跨目录的原子改名 | 「先写 .part 再 rename」的保证需要重新设计 |

### 现在的做法

```
1. 下载到 cacheDir/downloads/xxx.part.mp3     ← 私有目录，随便写
2. 校验（时长 / 码率 / 文件头）               ← 与上游完全一致
3. 打标签（jaudiotagger 直接改本地文件）      ← 与上游一致
4. MediaStore.insertAudio() 拿 URI，IS_PENDING=1
5. 拷贝字节进 URI
6. IS_PENDING=0（此时才对其他应用可见）
7. 删临时文件
8. 曲库记录 contentUri + displayName
```

**关键保证仍然成立**：第 6 步之前文件对系统不可见，所以半截文件不会混进音乐库。
只是「原子性」从文件系统层面转移到了 MediaStore 的 `IS_PENDING` 机制。

### 曲库字段的变化

```diff
- path TEXT NOT NULL UNIQUE
+ content_uri TEXT NOT NULL UNIQUE
+ display_name TEXT
```

`library.py` 里 `Path(item["path"]).exists()` 这类判断，
现在退化为「URI 格式合法即认为存在」（见 `LibraryDb.uriExists`）。
真实存在性检查在播放/删除时由 `ContentResolver` 抛异常来体现。

---

## 二、四条业务规则：**一行都不能改**

这四条是上游作者踩坑攒下来的，都在 `DownloadManager.kt` 里，
改动前请先想清楚后果。

### 1. 试听片段检测

```kotlin
val shortLimit = minOf(job.track.duration * 0.6, job.track.duration - 15.0)
if (actualDuration < shortLimit) { 丢弃 }
```

有些站点对未付费用户只返回 30 秒片段，但 HTTP 200、Content-Length 正常，
光看响应头完全看不出来。必须读真实音频时长比对。

### 2. 码率异常检测

```kotlin
if (size * 8.0 / actualDuration < 48_000.0) { 丢弃 }
```

同上，试听片段或错误文件的码率会低到离谱。

### 3. 文件头嗅探

```kotlin
val detected = Http.sniffExt(head)   // fLaC / ID3 / OggS / RIFF / FORM / ftyp
if (detected.isNotEmpty() && target.ext == "mp3") job.ext = detected
```

URL 后缀完全不可信。有站点把 FLAC 挂在 `.mp3` 链接后面。
**注意**：嗅探到真实格式后，临时文件必须改名（`xxx.part.mp3` → `xxx.part.flac`），
否则 jaudiotagger 会按错误的后缀选解析器，打标签失败。

### 4. 错误页识别

```kotlin
if (Http.sniffExt(head).isEmpty() && suspiciousPayload(contentType, head)) { 报错 }
```

**顺序很重要**：先看文件头，认得出音频容器就放行。
因为 Jamendo 这类站点用 `Content-Type: text/html` 声明真正的音频文件，
只看 Content-Type 会误杀。

---

## 三、为什么不用 Ktor / NanoHTTPD / Room

生成这份代码的环境**没有 JDK 和 Android SDK**，无法编译验证。
在这种约束下，「API 我确定」比「功能更全」重要得多。

| 候选 | 放弃原因 |
|---|---|
| Ktor Server CIO | API 版本敏感（2.x 没有官方 SSE 插件），我可能记错签名 |
| NanoHTTPD | SSE 支持要自己处理 chunked，省不了多少事 |
| Room | 需要 KSP 注解处理器，多一个版本敏感环节；原项目本就是裸 SQL，`SQLiteOpenHelper` 更忠实 |

**自写 HTTP 服务的边界**（够用，但不通用）：

- ✅ GET / POST / PUT / DELETE
- ✅ JSON body（Content-Length）
- ✅ SSE（chunked transfer encoding）
- ✅ Range 请求（音频拖动进度）
- ❌ 分块上传（multipart）— 这个 API 面用不到
- ❌ HTTP/2、WebSocket — 用不到
- ❌ keep-alive 复用 — 每请求一线程 + `Connection: close`，本地回环够快

---

## 四、SSE 的两个实现细节

### 为什么必须 chunked

前端用的是浏览器原生 `EventSource`：

```javascript
// web/app.js:584, 947
const source = new EventSource("/api/search/stream");
```

如果响应没有 `Content-Length` 也不是 chunked，HTTP/1.1 客户端会一直读到连接关闭，
`EventSource` 就永远收不到消息。所以必须：

```
Transfer-Encoding: chunked

<hex-len>\r\n<data>\r\n
0\r\n\r\n          ← 结束标记
```

### 心跳

`/api/events` 每 15 秒发一次 `: ping\n\n`（SSE 注释行）。
不加心跳的话，手机切后台再回来时连接可能已被系统回收，前端却不知道。

**并发写要注意**：心跳协程和事件收集协程都会写同一个 `OutputStream`，
必须用 `Mutex` 串行化，否则会出现交错的半个 chunk。

---

## 五、前台服务：Android 独有的必需品

桌面端进程常驻，不存在这个问题。Android 上：

- 息屏 1 分钟后进入 Doze，普通后台任务被冻结
- 批量下载动辄十几分钟，没有前台服务基本跑不完
- Android 14（targetSdk 34）要求声明 `foregroundServiceType`

```xml
<service
    android:name=".service.DownloadService"
    android:foregroundServiceType="dataSync" />
```

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
```

**不声明 `FOREGROUND_SERVICE_DATA_SYNC` 会直接崩溃**，不是警告。

`DownloadService` 的职责很窄：只负责「把进程标成前台」+「显示进度」。
下载逻辑全在 `DownloadManager`，两者通过 `SharedFlow` 通信。

队列空闲时 `stopSelf()`，避免常驻通知栏。

---

## 六、jaudiotagger 的已知风险

`tagging.py` 用 mutagen，Android 上没有等价物。选了 jaudiotagger（`net.jthink:jaudiotagger:3.0.1`）。

**风险**：它依赖部分桌面 JDK 能力，在 Android 上可能抛
`NoClassDefFoundError: Ljava/awt/...`。

**当前对策**：`Tagging.kt` 里所有入口都用 `catch (Throwable)` 兜住。

```kotlin
} catch (t: Throwable) {
    Logs.w("写入标签失败（${file.name}）：${t::class.simpleName} ${t.message}")
    false
}
```

表现是「下载成功，但文件没有内嵌标题/封面/歌词」，主流程不受影响。
这与上游 `embed_metadata` 的 `try/except: return False` 语义一致。

**若实测确实不可用**，替换方案：

1. **mp3agic**（`com.mpatric:mp3agic:0.9.1`）— 只支持 MP3，Android 兼容性好
2. 只对 MP3 打标签，FLAC 跳过
3. 自己写 FLAC 的 Vorbis Comment + PICTURE block（工作量大但可控）

---

## 七、几个容易踩的小坑

### 7.1 `EMOJI_RE` 必须用码点写法

```kotlin
// ❌ 错：Java 正则对代理对（surrogate pair）的字符区间匹配是错位的
Regex("[\uD83C\uDF00-\uD83E\uAFFF]")

// ✅ 对：用 \x{...} 表示码点
Regex("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{1F1E6}-\\x{1F1FF}\\x{FE0F}]")
```

### 7.2 `URLDecoder` 会把 `+` 转成空格

path 参数里的 `+` 是字面加号，不是空格。`urlDecodePath` 先把它转义再解：

```kotlin
private fun urlDecodePath(text: String): String =
    urlDecode(text.replace("+", "%2B"))
```

### 7.3 `readHeaderBlock` 不能用 `BufferedReader`

`BufferedReader` 会预读，把 body 字节也吃进缓冲区，导致后续 `Content-Length` 读取错位。
必须逐字节读到 `\r\n\r\n`。

### 7.4 UA 刻意没改

```kotlin
const val UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) ... Chrome/131.0.0.0 ..."
```

看起来「Android 应用应该用 Android UA」，但**不能改**：
部分站点按 UA 返回不同结构的响应，改了就不是等价移植了。

### 7.5 `channelFlow` 里累加要用原子量

```kotlin
// ❌ 多个 launch 并发写，会丢计数
var total = 0
launch { total += outcome.tracks.size }

// ✅
val total = AtomicInteger(0)
launch { total.addAndGet(outcome.tracks.size) }
```

---

## 八、已知限制

| 限制 | 原因 | 影响 |
|---|---|---|
| `/api/playlist` 返回 501 | 上游 `playlist.py` 未翻译 | 前端「导入歌单」会报错 |
| 只有 3 个音源 | 其余 8 个未翻译 | 搜索结果比桌面版少 |
| 曲库 `exists` 判断宽松 | 无 Context 引用 | 文件被外部删除时，前端不提示「已失效」 |
| 音频流不支持 keep-alive | 每请求一线程 | 拖动进度条会重建连接，本地回环影响可忽略 |
| release 复用 debug 签名 | 自用便利 | 不能上架，也不能覆盖安装别人的包 |

---

## 九、如果要在真机上 debug

```bash
# 只看本应用日志
adb logcat -s MusicDock:V

# 看 WebView 的 console.log（前端报错时用）
adb logcat | grep -i "chromium"

# 确认服务在监听
adb shell "cat /proc/net/tcp | grep 224D"   # 224D = 8765 的十六进制

# 看 MediaStore 里到底写进去了什么
adb shell content query --uri content://media/external/audio/media --projection _display_name:relative_path
```

最有效的手段仍是**分步落文件打点**：在 `MusicDockApp.onCreate`、`LocalApiServer.start`、
`MainActivity.waitForServerThenLoad` 三处加 `Logs.i`，能定位 90% 的启动问题。

---

## 十、编译期踩坑实录

以下 8 个问题都是**静态检查发现不了、只有真正跑编译器才会暴露**的。
首次 `assembleDebug` 一次性报出 11 个错误，逐一修完后归零。

### 10.1 Kotlin 块注释**可以嵌套**（C/Java 不行）

注释里写了 `/api/*`，其中的 `/*` 又开了一层注释：

```kotlin
/**
 * 前端仍然用相对路径请求 /api/*，     ← 这里的 /* 开启了嵌套
 */
```

Kotlin 要求嵌套层数配平，于是后面每个 `*/` 都被当成内层闭合，
**整个文件从那一行起全被吞进注释**，编译器只在末尾报一句
`Unclosed comment`，完全指不到真凶。

> 规则：注释里不要出现 `/*`。写 `/api/` 或者 `/api/xxx` 都可以。
> 这个坑同样适用于 `http://`、`/*.js` 这类文本。

### 10.2 内部类名会遮蔽 import 的同名类

文件里定义了 `private class Request(...)` 作为 HTTP 请求模型，
同时 `import okhttp3.Request`。结果 `Request.Builder()` 被解析到内部类，
报 `Unresolved reference: Builder`。

修法：写全限定名 `okhttp3.Request.Builder()`，并留注释说明原因。

### 10.3 `var enabled` + `fun setEnabled` 会撞 JVM 签名

```kotlin
var enabled: Boolean = true
fun setEnabled(value: Boolean) { enabled = value }   // ← 编译失败
```

Kotlin 为 `var` 生成的 setter 已经是 `setEnabled(Z)V`，再手写一个就
`Platform declaration clash`。删掉手写版本，外部直接 `Mirrors.enabled = false`。

### 10.4 jaudiotagger 必须用 `AndroidArtwork`，不能靠 catch 兜底

原本以为「awt 缺失时 catch 住就行」，实测 dex 里确实有 6 处 `java/awt` 引用
（`Graphics2D` / `BufferedImage` / `AffineTransform` 等），都在
`StandardArtwork` 的图片解析路径上。

**jaudiotagger 3.0.1 自带 `AndroidArtwork`**（用 `BitmapFactory`，不碰 awt）：

```kotlin
val artwork = org.jaudiotagger.tag.images.AndroidArtwork()
artwork.setBinaryData(cover)
artwork.setMimeType("image/jpeg")
artwork.setDescription("Cover")
artwork.setPictureType(3)
runCatching { artwork.setImageFromData() }   // 解析宽高，失败不影响数据
tag.addField(artwork)
```

`ArtworkFactory.createArtworkFromFile` 走的是 `ImageHandlingFactory` 的自动检测，
不保证在 Android 上选对实现——所以这里显式用 `AndroidArtwork`，
只在它失败时才降级到通用工厂。

### 10.5 `ByteArray.take(n)` 返回 `List<Byte>` 而不是 `ByteArray`

```kotlin
val head = response.body?.bytes()?.take(2048) ?: ByteArray(0)
// head 被推断成 Any —— 后面 head.isNotEmpty() / head.take(16) 全部报错
```

正确写法：

```kotlin
val raw = response.body?.bytes() ?: ByteArray(0)
val head = if (raw.size > 2048) raw.copyOf(2048) else raw
```

### 10.6 `BufferOverflow` 在 `channels` 包，不在 `flow` 包

```kotlin
import kotlinx.coroutines.channels.BufferOverflow   // ✅
import kotlinx.coroutines.flow.BufferOverflow       // ❌ 不存在
```

### 10.7 表达式体函数里不能 `return`

```kotlin
fun embedMetadata(...): Boolean = try {
    val tag = audio.tagOrCreateAndSetDefault ?: return false   // ❌
    ...
}
```

改成块体 `fun embedMetadata(...): Boolean { return try { ... } }` 即可。

### 10.8 Java 不读 `http_proxy` 环境变量

本机构建时报 `PKIX path building failed`，看起来像证书问题。
实际排查：`curl` 走代理成功，Java **直连**被拦——Java 只认
`-Dhttps.proxyHost` 系统属性，不认环境变量。

```bash
GRADLE_OPTS="-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=62015 \
             -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=62015"
```

`build-local.sh` 已经自动从 `$HTTPS_PROXY` 解析并注入，无需手写。

---

## 十一、构建环境备忘（本机）

本机沙箱里 `brew install --cask` 会因 `sandbox_apply: Operation not permitted` 失败，
所以构建链是手工装的，全部放在工程内的隐藏目录：

| 组件 | 位置 | 来源 |
|---|---|---|
| JDK 17 | `/opt/homebrew/opt/openjdk@17/...` | 已预装 |
| Android cmdline-tools | `.android-sdk/cmdline-tools/latest` | Google 官方 zip |
| SDK Platform 34 / Build-Tools 34 | `.android-sdk/` | `sdkmanager` |
| Gradle 8.7 | `.gradle-dist/gradle-8.7` | 华为云镜像（官方 CDN 仅 60KB/s） |

统一入口：`./build-local.sh assembleDebug`

> 这些目录都在 `.gitignore` 里，不会进版本库。换机器时删掉重装即可。


---

## 十二、v2.1.1 同步（2026-12-22）

上游 v1.0.1 → v2.1.1 跨了 2.0 大改版（液态玻璃播放器 + Rust 桌面版 + 官方移动端测试版）。
真正要移植的后端改动很少，前端是整体替换。

### 12.1 前端（整体替换，14 个文件，原样拷贝）

| 文件 | 说明 |
|---|---|
| `index.html` / `app.js` / `styles.css` | 2.0 改版，入口脚本拆分 |
| `glass.css` / `liquid.js` | 液态玻璃主题 + WebGL 封面球着色器 |
| `player.js` / `rows.js` / `lyrics.js` / `accounts.js` | 播放器 / 列表行 / 歌词 / 账号弹窗 |
| `sleeve.svg` / `tide.svg` / `tide.lrc` / `tide.mp3` | 示例曲目「潮汐来信」资源（mp3 约 1.2 MB） |
| `favicon.svg` | 未变 |

注意：v2.1.1 的 index.html 改成**相对路径** `static/...`、`api/...`（v1.0.1 是 `/static/...`）。
页面根路径是 `/`，相对路径仍解析到 `/static/...`，路由无需改。

### 12.2 后端（上游 api.py 仅 2 处改动）

1. **新增 `GET /api/artwork/{uid}`**（`handleArtwork`）：
   2.0 封面球用 WebGL 把封面当纹理，跨域图会污染 canvas，所以走本地同源代理。
   网易云搜索结果图是 `param=240y240` 缩略图，先尝试换 `param=900y900` 大图
   （带 `Referer: https://music.163.com/`，4s 超时），失败再退回原 URL（https 化，6s）。
   响应带 `Cache-Control: private, max-age=3600` 与 `X-Content-Type-Options: nosniff`。
   `CoverService.fetchImage` 增加可选 `referer` 参数以支持这一点。
2. **曲库歌词旁挂 `.lrc` 的编码回退**（utf-8-sig → gb18030）：
   Android 版没有「读旁挂 .lrc」路径（歌词走内嵌标签 + 在线匹配），**不适用，未移植**。

### 12.3 其它适配

- `serveAsset` 补 `.mp3`（audio/mpeg）与 `.lrc`（text/plain）MIME，否则 `<audio src="static/tide.mp3">` 不可用。
- `noCompress` 增加 `mp3` / `lrc`。
- WebView 打开 `setSupportMultipleWindows(true)` 并实现 `onCreateWindow`：
  `accounts.js` 的「官网扫码」用 `window.open` 打开平台官网，没有这个回调点击无反应（交给系统浏览器）。
- 版本号：`Config.VERSION` → `2.1.1`，`versionName` → `2.1.1-android`，`versionCode` → `2`。
- 启动自检新增 `/static/glass.css` 探测。


### 12.5 真机问题修复（2026-12-22，未推送待确认）

**试听「无法播放 / 这个音源暂时没有公开试听」**

- 根因：`network_security_config.xml` 之前只对 127.0.0.1/localhost 放行明文 HTTP，
  而各音源直链大量是 `http://`（网易云 m7xx.music.126.net、酷我、酷狗等）。
  OkHttp 访问时抛 `CLEARTEXT communication not permitted`，试听代理和下载都会失败；
  桌面版 Python 没有这条系统限制，所以电脑能播、手机不能。
- 修复：`<base-config cleartextTrafficPermitted="true" />` 全局放行明文。
- 另外把 `handlePreview` 改成「候选列表」：先镜像/无损、再标准音质，两个候选都保留；
  逐个尝试上游直链，校验状态码与 Content-Type（挡住 200 的 HTML/JSON 错误页），
  失败自动换下一个候选，全部失败才回 502。

**账号登录方式（扫码 → 微信 / 手机验证码）**

- 新增 App 内登录浮层（MainActivity.openLoginWindow）：
  `window.open` 不再跳系统浏览器，而是在 App 内用 WebView 打开平台官网登录页；
  用桌面 UA + 可缩放，官网登录弹窗里有「微信登录 / 手机验证码 / 扫码」入口；
  非 http(s) 协议（weixin://、mqqapi:// 等）交给系统对应 App。
- `accounts.js` / `index.html` 文案同步：按钮「扫码登录」→「登录」/「微信 / 手机号登录」，
  弹窗标题「登录平台账号」，每个平台下方标注可用登录方式。
- 说明：登录状态只保存在 WebView 的 CookieManager 里，搜索/下载/试听仍走公开接口，不依赖账号。

## 十三、旧版 WebView 兼容（安卓 15 用户「打不开、点按钮没反应」）

- 现象：顶部导航正常，但下方背景渐变纵向平铺成多条重复色带，所有按钮无响应。
- 根因：该手机系统 WebView 内核较旧（Chromium < 80）。不支持 `100dvh` → body 高度塌缩、`background` 纵向平铺；不支持 `?.` / `??=` 语法 → 整份 `app.js` 解析失败、事件未绑定；同时缺 `aspect-ratio`、`:is()`、`inset`、`replaceChildren`。
- 修复：
  - 新增 `assets/web/compat.js`（ES5，最先加载）：用 `CSS.supports("height","100dvh")` 判定旧内核并设 `__shiyinLegacyWebView`；补齐 `replaceChildren` / `ResizeObserver` / `AbortController` / `String.matchAll` / `webkitAudioContext`；把脚本错误显示在屏幕底部便于用户截图反馈。
  - 6 个业务脚本用 esbuild 转译到 `chrome58`（去掉 `?.` / `??` / `??=` / 可选 catch 绑定等），不打包、保持全局函数互相引用。
  - 样式表补回退：`dvh` → 前置 `vh`、`.orb` 显式宽高、`inset` 前置四边、`:is()` 展开、`--edge` 与 `min()/clamp()` 加回退；旧内核跳过 WebGL（`liquid.js` 检测 `__shiyinLegacyWebView`），改用 CSS 静态渐变圆球背景。
  - `desktop/web/` 同步同一份前端。
- 后续改动前端脚本时，改完需重新转译（每个文件单独执行，不要打包）：
  `esbuild <file> --target=chrome58 --charset=utf8 --allow-overwrite --outfile=<file>`，
  再把 `app/src/main/assets/web/` 同步到 `desktop/web/`。
