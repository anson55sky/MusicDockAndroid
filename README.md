# 拾音 ShiYin（Android + iOS + macOS + Windows）

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-green.svg)](https://developer.android.com/)

**拾音（ShiYin）** 是一款本地优先的多音源音乐搜索、下载与播放工作台，覆盖 **Android / iOS / macOS / Windows** 四端，包名 `com.sky.shiyin`，使用全新液态球图标。

> 想直接装？到 [Releases](https://github.com/anson55sky/MusicDockAndroid/releases) 下载 APK 即可（包名 `com.sky.shiyin`，与旧版不同，需要卸载旧版后安装）。

**方案 C1**：Kotlin 重写后端 + WebView 保留原前端。前端 v2.1.1 共 14 个文件打入 assets，
仅 `accounts.js` / `index.html` 改了登录文案（扫码 → 微信 / 手机号登录），其余原样未动，
因为它本来就是浏览器应用，而且上游已经做了移动端适配（`styles.css` 里有 1080/820/560 三个断点）。

> 上游自 v2.1.1 起在 `mobile/` 里也带了一个原生 Android 轻量测试版（Java，原生 UI，未发安装包）。
> 本项目与它不是一回事：这里是完整的 Web 前端移植，功能与桌面版一致（11 音源 / 下载队列 / 曲库 / 歌单 / 歌词封面）。

---

## 当前完成度

| 层 | 状态 | 说明 |
|---|---|---|
| 工程骨架 | ✅ | Gradle 8.7 + AGP 8.5.2 + Kotlin 1.9.24 |
| core 层 | ✅ | Models / Quality / TextUtils / Config / Http，复用度 85–100% |
| 源适配器 | ✅ **11 / 11** | 全部翻译完成，含 GD 镜像增强 |
| 聚合搜索 | ✅ | 并发 + 单源超时 + 重排序 + 结果缓存 |
| 下载队列 | ✅ | 四条防坑规则全部保留，见 `PORTING_NOTES.md` |
| 标签写入 | ✅ | mutagen → jaudiotagger（有降级兜底） |
| 落盘 | ✅ | MediaStore，Android 10+ 走 RELATIVE_PATH，26–28 走 DATA |
| 曲库 | ✅ | SQLiteOpenHelper（原项目本就是裸 SQL，未用 Room） |
| 本地 HTTP 服务 | ✅ | 26 个路由，手写 HTTP/1.1，含 SSE 与 Range |
| 同源封面代理 | ✅ | `/api/artwork/{uid}`，网易云 900x900 大图（v2.1.1 新增） |
| WebView 宿主 | ✅ | 全屏加载 `127.0.0.1:8765` |
| 前台服务 | ✅ | 防 Doze 杀进程，带进度通知 |
| 歌单导入 | ✅ | 网易云 / 酷我 / QQ 三种公开歌单链接 |
| 站内登录 | ✅ | App 内 WebView 打开平台官网，支持微信 / 手机验证码登录 |

---

## 快速开始

### 前置要求

- Android Studio（Koala 或更新版本，自带 JDK 17）
- Android SDK 34
- 一台 Android 8.0（API 26）以上的手机

### 构建

```bash
# 方式一：命令行（需要先配置好 Android SDK）
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew assembleDebug

# 产物：app/build/outputs/apk/debug/app-debug.apk
```

```bash
# 方式二：Android Studio
# File → Open → 选择本目录 → 等待 Gradle Sync → Run
```

### 安装

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

首次启动会申请通知权限（Android 13+）和读取音频权限；允许后下载进度才能显示在通知栏，本地歌曲扫描才可用。

> ⚠️ **侧载安装会弹系统安全提醒**（荣耀/华为的「未经安全审核」「未通过开发者验证」、iOS 的「信任开发者」），
> 这是未上架自签应用的正常提示，如何处理见 **[docs/INSTALL.md](docs/INSTALL.md)**（含逐屏截图说明）。
> 从旧版升级需要先卸载旧版（包名已改为 `com.sky.shiyin`）。

---

## 目录结构

```
MusicDockAndroid/
├── app/src/main/
│   ├── assets/web/              # 上游前端，原样拷贝，未改动
│   ├── java/com/sky/shiyin/
│   │   ├── MainActivity.kt      # WebView 宿主（唯一界面）
│   │   ├── MusicDockApp.kt  # 应用装配（内部类名保留）      # 装配所有服务，等价于上游 cli.py 的 serve
│   │   ├── core/                # 基础设施：配置、模型、HTTP、文本、音质
│   │   ├── sources/             # 音源适配器 + 注册表 + 镜像
│   │   ├── data/                # SQLite 曲库
│   │   ├── service/             # 搜索、下载、标签、封面、歌词、MediaStore
│   │   └── web/                 # 本地 HTTP 服务（对应上游 api.py）
│   └── res/                     # 主题、图标、网络安全配置
├── desktop/                     # 桌面版（Rust + 系统 WebView，macOS / Windows）
│   ├── native/                  # Rust 后端 + macOS/Windows 原生窗口
│   ├── web/                     # 与手机端同一份前端
│   └── packaging/               # 图标与 Windows 打包脚本
├── mobile/                      # iOS 原生版
│   ├── ios/                     # Xcode 工程 + SwiftUI 源码，见 mobile/ios/README.md
│   ├── shared/                  # 着色器、示例曲目等共用资源
│   └── tests/                   # CoreTests.swift
└── docs/
    ├── BUILD.md                 # 构建与排错
    ├── TRANSLATION_MAP.md       # Python → Kotlin 逐函数对照
    └── PORTING_NOTES.md         # 移植坑点与设计决策
```

---


---

## 2.2.0（拾音 ShiYin）更新

- **品牌独立**：更名「拾音 / SHIYIN」，安卓与 iOS 换用 AGNES 2.5flash 生成的液态球新图标，包名改为 `com.sky.shiyin`
- **本地歌曲**（两端）：安卓扫描 MediaStore 全盘音频 + SAF 自选目录；iOS 扫描「文件」App 目录 + 自选目录书签。均通过**拾音内置播放器**播放，支持列表循环 / 单曲循环 / 随机播放 / 顺序播放
- **安卓后台播放保活**：新增 `mediaPlayback` 前台服务 + 部分唤醒锁，切到其他 App 不再中断
- **搜索历史**（两端）：本地保存最近 10 条搜索词，可一键重搜或清空
- **iOS 音源补齐**：新增 QQ 音乐搜索与酷狗音乐（搜索 + 解析），音源面板现列出全部 11 个在线音源；汽水音乐因匿名接口需字节风控签名暂未接入

## 桌面版（macOS / Windows）

基于 Rust + 系统 WebView（macOS WKWebView / Windows WebView2），与手机端共用前端与后端接口规范，约 3.9 MB。
macOS 已在本机编译出 DMG/ZIP；Windows 需在 Windows 电脑上执行一键打包脚本。详见 [`desktop/README.md`](desktop/README.md)。

---

## iOS 版

`mobile/` 下是上游的**原生 SwiftUI 轻量版**（不是 WebView 壳）：液态球、搜索、试听、下载、曲库、站内登录。
已用 Xcode 27.0 + iOS 27 模拟器编译运行通过（核心测试通过、网易云搜索与直链解析实测可用）。
构建、模拟器运行、真机免费 Apple ID 签名步骤见 [`mobile/ios/README.md`](mobile/ios/README.md)。

> 与安卓版差别：iOS 是上游轻量版（10 音源、无镜像无损）；安卓是完整 C1 移植（11 音源 + 镜像无损 + 完整前端）。

---

## 与上游的关键差异

| 项 | 上游 | 本工程 | 原因 |
|---|---|---|---|
| 落盘 | 直接写 `~/Music/MusicDock` | MediaStore + `content://` URI | Android 10+ Scoped Storage |
| 曲库字段 | `path` | `content_uri` + `display_name` | 同上 |
| 后台任务 | 进程常驻 | 前台 Service + 通知 | Doze / 电池优化会杀后台 |
| 标签库 | mutagen | jaudiotagger | 生态差异，有降级兜底 |
| HTTP 服务 | FastAPI + uvicorn | 手写 ServerSocket | 零第三方依赖，降低构建失败风险 |
| 并发模型 | asyncio | Kotlin Coroutines | 语言差异 |
| 「定位文件」 | `open -R` / `explorer` | 系统播放器 Intent | Android 无对应能力 |

---

## 上游功能对照

上游 `musicdock/` 的全部模块均已翻译，无遗漏：

| 上游模块 | 状态 |
|---|---|
| `models` / `quality` / `textutils` / `config` / `http` | ✅ |
| `sources/` 11 个适配器 + `mirrors` | ✅ |
| `search` / `download` / `tagging` / `cover` / `lyrics` / `library` | ✅ |
| `playlist`（网易云 / 酷我 / QQ） | ✅ |
| `api`（26 个路由，含 v2.1.1 的 `/api/artwork`） | ✅ |
| `cli` | ✅ 等价物为 `MusicDockApp` + `DownloadService` |

## 构建状态

已在本机用 **JDK 17 + Android SDK 34 + Gradle 8.7** 完整构建通过，**零警告**：

| 产物 | 版本 | 大小 | 签名 |
|---|---|---|---|
| `ShiYin-2.2.0-debug.apk` | 2.2.0（versionCode 3） | 6.1 MB | debug（工程内 `debug.keystore`） |

```bash
./build-local.sh assembleDebug      # 或 assembleRelease
```

首次编译一次性报了 11 个错误（嵌套注释、命名遮蔽、JVM 签名冲突等），
已全部修复并记录在 `docs/PORTING_NOTES.md` 第十节；v2.1.1 同步改动见第十二节。

## 已知限制

1. **真机验证情况**：核心功能（聚合搜索、试听、下载、曲库、本地播放、后台保活）已在真机实测；
   个别音源封面/时长、付费曲目解析取决于源站策略。
2. **从旧版升级需要卸载**：2.2.0 改名为「拾音」并换了包名 `com.sky.shiyin`（旧版为 `com.ruic.musicdock`），
   不能直接覆盖安装。已下载到手机里的音频文件不受影响，App 内曲库记录会清空。
   从 2.2.0 起 keystore 已固定进工程（`debug.keystore`），后续版本可正常覆盖升级。
3. **侧载安全提示**：未上架应用必然触发厂商安全提醒 / iOS 信任开发者，说明见 `docs/INSTALL.md`。
4. **release 复用 debug 签名**：自用侧载没问题，但不能上架、不能覆盖安装别人的包。
5. **jaudiotagger 的 awt 依赖**：已改用 `AndroidArtwork` 绕开（见 `PORTING_NOTES` 10.4），
   但 dex 里仍残留 `java/awt` 符号（jaudiotagger 整包打入所致），只要不调用
   `StandardArtwork` 就不会触发。
6. **曲库 `exists` 判断宽松**：文件被外部删除时，前端不会立即提示「已失效」。
7. **汽水音乐暂未接入**：匿名搜索接口需要字节风控签名或登录 Cookie，见 `PORTING_NOTES` 第十二节之后。

---

## 许可

上游为 [MIT License](https://github.com/HRuiCcc/RuiC-MusicDock/blob/main/LICENSE)，本移植版沿用，见 [LICENSE](LICENSE)（已保留上游版权声明）。

**注意**：上游聚合的是各商业平台的公开接口，自行侧载使用没有问题；
但上架应用商店会因版权与审核问题无法通过。
