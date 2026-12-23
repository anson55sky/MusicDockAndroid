# MusicDock for iOS（原生 SwiftUI 版）

来源：上游 [RuiC-MusicDock](https://github.com/HRuiCcc/RuiC-MusicDock) v2.1.1 的 `mobile/ios/`，
原样同步（`mobile/shared/`、`mobile/tests/` 一并带上，工程引用 `../shared/` 的资源）。
本机已用 **Xcode 27.0（Xcode-beta）+ iOS 27 模拟器** 编译通过并运行验证，核心测试通过。

## 这是什么

- 原生 SwiftUI 界面（不是 WebView 壳）：液态球、搜索、试听（AVPlayer）、下载、曲库、站内登录
- 音源：网易云 / 酷我 / 5sing / Audius / ccMixter / 维基共享 / Jamendo / FMA / 互联网档案馆 / QQ 音乐（+ 本地导入、示例曲目）
- 与安卓移植版的区别：安卓是 WebView + Kotlin 后端（完整 11 音源 + 镜像无损）；iOS 是上游的**轻量原生版**，没有镜像无损

## 目录

```
mobile/
├── ios/        # Xcode 工程 + Swift 源码（MusicDock.swift / Sources.swift / Player.swift / Library.swift / Orb.swift / Accounts.swift / Authorization.swift / Account.swift）
├── shared/     # 共用资源（liquid.frag 着色器、tide.jpg、tide.lrc、accounts.json、account-ui.js）
└── tests/      # CoreTests.swift（离线解析与安全测试）
```

## 构建前：把 Xcode 设为当前工具链

本机 `xcode-select` 还指着命令行工具，`xcodebuild` 会报 `requires Xcode`。二选一：

```bash
# 方式一：切换全局（需要密码）
sudo xcode-select -s /Applications/Xcode-beta.app/Contents/Developer

# 方式二：只对当前命令生效
export DEVELOPER_DIR=/Applications/Xcode-beta.app/Contents/Developer
```

## 跑模拟器

```bash
cd mobile/ios

# 1) 核心测试（离线，秒出）
xcrun swiftc -swift-version 5 -parse-as-library Sources.swift Account.swift ../tests/CoreTests.swift -o build/CoreTests
./build/CoreTests     # 输出: MusicDock Swift core and account tests passed

# 2) 构建模拟器 App
xcodebuild -project MusicDock.xcodeproj -scheme MusicDock -configuration Debug \
  -destination 'generic/platform=iOS Simulator' -derivedDataPath build/DerivedData \
  CODE_SIGNING_ALLOWED=NO build

# 3) 装进模拟器运行
xcrun simctl boot "iPhone 17"
xcrun simctl install booted build/DerivedData/Build/Products/Debug-iphonesimulator/MusicDock.app
xcrun simctl launch booted com.sky.shiyin
```

> **沙箱环境注意**：如果 `xcodebuild` 报
> `external macro implementation type 'SwiftUIMacros.StateMacro' could not be found` /
> `sandbox_apply: Operation not permitted`，是 SwiftUI 宏插件被沙箱挡了。
> 加一个编译参数即可绕过：
> `OTHER_SWIFT_FLAGS='$(inherited) -disable-sandbox'`（在 Xcode 图形界面里构建不需要）。

## 装到 iPhone 真机（免费 Apple ID）

本机已有 `Apple Development` 证书，但 Xcode 里还没登录 Apple ID，命令行无法自动签名。步骤：

1. 打开 Xcode-beta → 菜单 **Settings → Accounts → +** → 登录你的 Apple ID
2. 打开 `mobile/ios/MusicDock.xcodeproj` → 左侧选 **MusicDock** target → **Signing & Capabilities**
   - 勾选 *Automatically manage signing*
   - **Team** 选你的 *Personal Team*（免费账号）
   - 如果提示 Bundle ID 被占用，把 `PRODUCT_BUNDLE_IDENTIFIER` 改成自己的（如 `com.sky.musicdock`）
3. iPhone 用数据线连 Mac → 手机点「信任此电脑」→ Xcode 顶部设备列表选你的 iPhone → 按 **⌘R**
4. iPhone 上首次安装后：
   - 打开 **设置 → 隐私与安全性 → 开发者模式**（iOS 16+ 必须）
   - 若提示「未受信任的开发者」，去 **设置 → 通用 → VPN与设备管理** 里信任该证书
5. **免费账号的坑**：描述文件 7 天过期，到期后 App 打不开，重新在 Xcode 里按 ⌘R 装一次即可；一个免费账号同时最多装 3 个自签 App

## 已知事项

- `GLKit` 在 iOS 27 SDK 里已弃用但可用，编译只有 deprecation 警告，不影响运行
- 上游说这套 iOS 代码「尚未在 Xcode 编译过」——本次已实测：编译通过、模拟器可运行、搜索与解析可用

---

## 拾音 2.2.1 变更

- 更名「拾音 / SHIYIN」，Bundle ID `com.sky.shiyin`，新液态球图标
- 音源补齐：QQ 音乐搜索、酷狗音乐（搜索 + 解析）；音源面板列出 11 个在线音源
- 本地音乐：曲库页新增「本地扫描 / 选目录」；可扫描「文件」App 中的音频或授权文件夹，用内置 AVPlayer 播放
- 播放模式：列表循环 / 单曲循环 / 随机播放 / 顺序播放（4 档）
- 搜索历史：最近 10 条，保存在 UserDefaults
- 检查更新：启动自动检测 + 设置页手动检查，弹窗可选更新或暂不更新
- 汽水音乐因匿名接口需字节风控签名，暂未接入

## 发给其他用户用（分发）

免费 Apple ID 只能给自己装（7 天过期），不能分发。要给别人用需加入 **Apple Developer Program（$99/年）**，然后二选一：

1. **TestFlight（推荐）**：Archive 后上传到 App Store Connect → 在 TestFlight 里添加内测用户或生成公开邀请链接 → 对方装 TestFlight App 后点链接安装；每版 90 天有效，最多 1 万测试员
2. **Ad Hoc**：在开发者后台登记对方设备的 UDID（最多 100 台/年），导出 Ad Hoc 签名 IPA 发给对方安装；一年有效

> 不建议上架 App Store：本项目聚合商业平台公开接口，审核大概率因版权被拒。
