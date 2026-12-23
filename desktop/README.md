# 拾音 ShiYin · 桌面版（macOS / Windows）

基于 Rust + 系统 WebView 的桌面端，与手机端共用同一份前端（`desktop/web/`）和数据模型，无 Electron、无 Python 依赖。

| 平台 | 系统 WebView | 产物 | 本机可否构建 |
|---|---|---|---|
| macOS 14+（Apple 芯片） | WKWebView | `拾音.app` / DMG / ZIP | ✅ 已在本机构建并验证 |
| Windows 10/11 | WebView2 | `ShiYin.exe` + 便携 ZIP + 安装包 | 需在 Windows 电脑上构建（本机 macOS 无法交叉编译 WebView2 应用） |

## macOS

```bash
cd desktop/native
./build.sh      # 生成 ../dist/rust/拾音.app（约 3.9 MB，临时签名）
./package.sh    # 生成 DMG、ZIP 与 SHA256SUMS.txt（Apple 芯片）
open ../dist/rust/拾音.app
```

- 应用使用临时 ad-hoc 签名，未做 Apple 公证；若 macOS 拦截，右键 →「打开」即可
- 数据目录：`~/.shiyin/library.db`，下载目录：`~/Music/拾音`（可用 `SHIYIN_HOME` / `SHIYIN_MUSIC_DIR` 覆盖）

## Windows

在 Windows 10/11 电脑上安装 Rust stable（https://rustup.rs），在本仓库根目录打开 PowerShell：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File desktop\packaging\build_desktop_windows.ps1
```

产物：
- `desktop/dist/native/ShiYin/ShiYin.exe`（约 5 MB，含 `web/` 与 `WebView2Loader.dll`）
- `desktop/dist/ShiYin-2.2.1-Windows-x64-portable.zip`
- `desktop/dist/installer/ShiYin-Setup-2.2.1.exe`（需要 Inno Setup 6，脚本会尝试用 winget 自动安装）

> Windows 10/11 自带或可通过 Edge 安装 WebView2 运行时；不需要管理员权限（单用户安装）。

## 与手机端同步的功能

- 11 个在线音源聚合搜索、无损优先下载、封面/歌词归档
- 本地歌曲扫描（`~/Music/拾音`、`~/Music`），内置播放器播放
- 播放模式（列表循环 / 单曲循环 / 随机 / 顺序）与播放页上下滑动切歌
- 搜索历史、自动筛选无公开试听歌曲、APP 更新提醒
- 锁屏/系统媒体控制：macOS 由系统 Now Playing 提供，Windows 通过系统媒体按键

## 回归检查

```bash
cd desktop/native
cargo test --locked
```

## 应用显示名

- macOS：`CFBundleName` 与 `CFBundleDisplayName` 均为「拾音」，包目录为 `拾音.app`，桌面 / 启动台 / Dock 显示中文名（压缩包文件名仍为英文 `ShiYin-<version>-macOS-<arch>`，避免下载乱码）
- Windows：安装包生成的桌面快捷方式、开始菜单项、卸载项均显示「拾音」；程序文件仍为 `ShiYin.exe`
