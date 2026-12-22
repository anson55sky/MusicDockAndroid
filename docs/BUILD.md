# 构建与排错

## 1. 环境要求

| 项 | 要求 | 检查命令 |
|---|---|---|
| JDK | **17**（Android Studio 自带 JBR 17/21 均可） | `java -version` |
| Android SDK | Platform **34** + Build-Tools 34.0.0 | SDK Manager |
| Gradle | 8.7（wrapper 已内置，无需手装） | `./gradlew -v` |
| 磁盘 | 首次构建约需 2 GB（Gradle 缓存 + 依赖） | — |

> 本工程**没有**在生成环境中编译过（那台机器无 JDK / SDK）。
> 代码经过静态检查，但首次 `./gradlew assembleDebug` 仍可能出现编译错误，
> 排错见第 4 节。

---

## 2. 用 Android Studio 构建（推荐）

1. `File → Open`，选择 `MusicDockAndroid` 目录（不是 `app` 子目录）
2. 等待右下角 Gradle Sync 完成。首次会下载 AGP / Kotlin / 依赖，约 3–10 分钟
3. 若提示 "Gradle JDK not configured"：`Settings → Build → Build Tools → Gradle → Gradle JDK` 选 17
4. 若提示 "Android SDK location not found"：在工程根目录建 `local.properties`：
   ```properties
   sdk.dir=/Users/你的用户名/Library/Android/sdk
   ```
5. 连上手机（开启 USB 调试），点 ▶ Run

---

## 3. 命令行构建

```bash
cd MusicDockAndroid

# 如果没配过 SDK 路径
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties

# Debug 包（用 Android 默认 debug 签名，可直接安装）
./gradlew assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk

# Release 包（本工程配置为复用 debug 签名，方便自用侧载）
./gradlew assembleRelease
# → app/build/outputs/apk/release/app-release.apk

# 安装
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 看日志（排查服务未启动 / 下载失败必用）
adb logcat -s MusicDock:V
```

> **release 复用 debug 签名**是自用场景的便利配置。
> 若要正式分发，请在 `app/build.gradle.kts` 里换成自己的 `signingConfigs`。

---

## 4. 常见错误与解法

### 4.1 `Unsupported class file major version` / `Unsupported Java`

Gradle 用了 JDK 21+ 或 11-。

```bash
# 确认版本
./gradlew -v | grep "JVM"

# 临时指定
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
./gradlew assembleDebug
```

Android Studio 里改：`Settings → Build → Build Tools → Gradle → Gradle JDK → 17`。

---

### 4.2 `Failed to find target with hash string 'android-34'`

SDK 34 没装。Android Studio：`Tools → SDK Manager → SDK Platforms → 勾 Android 14 (API 34) → Apply`。

---

### 4.3 `Could not resolve net.jthink:jaudiotagger:3.0.1`

依赖源被墙或 Maven Central 超时。在 `settings.gradle.kts` 的 `repositories` 里加国内镜像：

```kotlin
maven { url = uri("https://maven.aliyun.com/repository/public") }
maven { url = uri("https://maven.aliyun.com/repository/google") }
```

---

### 4.4 App 打开是白屏 / "无法访问此网站"

WebView 加载 `http://127.0.0.1:8765` 失败，说明本地服务没起来。

```bash
adb logcat -s MusicDock:V | grep -i "服务"
```

应该看到 `HTTP 服务监听 127.0.0.1:8765`。若没有：

- 检查 `AndroidManifest.xml` 里 `networkSecurityConfig` 是否生效（明文 HTTP 必须放行）
- 检查端口 8765 是否被占用（改 `Config.LOCAL_PORT` 与 `MainActivity.baseUrl` 保持一致）
- 检查 `MusicDockApp.onCreate` 是否被调用（`android:name=".MusicDockApp"` 是否写对）

---

### 4.5 搜索没结果，日志报 `UnknownHostException`

手机没网，或该音源在移动网络下被风控。先用「设置 → 音源」只勾一个源试。

---

### 4.6 下载完成但曲库里播放没声音

MediaStore 写入成功但播放失败，通常是 `IS_PENDING` 没解除。
检查 `MediaStoreHelper.finishPending` 是否被调用（`DownloadManager.publishToMediaStore` 里）。

---

### 4.7 `NoClassDefFoundError: Failed resolution of: Ljava/awt/...`

jaudiotagger 在 Android 上引用了桌面 JDK 的类。

**这是已知风险**。当前代码已用 `catch (Throwable)` 兜住，
表现是「下载成功但文件没有内嵌标签」，不影响主流程。

若想彻底解决，把 `service/Tagging.kt` 换成 [mp3agic](https://github.com/mpatric/mp3agic)
（仅支持 MP3，Android 兼容性更好）：

```kotlin
implementation("com.mpatric:mp3agic:0.9.1")
```

---

### 4.8 `Cleartext HTTP traffic to 127.0.0.1 not permitted`

`res/xml/network_security_config.xml` 没生效。确认 Manifest 里：

```xml
android:networkSecurityConfig="@xml/network_security_config"
```

且该文件对 `127.0.0.1` 与 `localhost` 都放行了 `cleartextTrafficPermitted="true"`。

---

## 5. 验收清单

装好后按顺序点一遍，全部通过才算移植成功：

- [ ] 打开 App 能看到界面（不是白屏）
- [ ] 搜索「周杰伦」能出结果，且结果逐个音源流入（不是一次性刷出）
- [ ] 点某一首能试听（进度条走动、有声音）
- [ ] 勾选 2–3 首点下载，通知栏出现进度
- [ ] 锁屏 1 分钟后解锁，下载仍在继续（前台服务生效）
- [ ] 下载完成后「曲库」标签页能看到
- [ ] 曲库里点播放能出声
- [ ] 用系统文件管理器能在 `内部存储/Music/MusicDock/` 看到文件
- [ ] 用第三方播放器（如 Poweramp）打开该文件，能看到标题/歌手/封面
- [ ] 删除曲库条目，文件也被删掉
