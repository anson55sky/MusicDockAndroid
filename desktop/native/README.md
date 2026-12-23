# 拾音 ShiYin · 桌面版

桌面版支持 macOS 14 及以上（Apple 芯片 Mac，使用系统 WebKit），以及 Windows 和 Linux（系统 WebView：WebView2 / WebKitGTK），不需要安装 Python、Node.js 或 Electron。浏览器入口保留。

> **Windows / Linux 桌面版**：`src/shell.rs` 使用原生窗口 + 系统 WebView（Windows WebView2 / Linux WebKitGTK）实现窗口、扫码登录、独立会话、工具栏、文件对话框、拖放和音频标签读取，应用目录约 4.8 MB。构建脚本见根目录 `packaging/build_desktop_windows.ps1` 与 `packaging/build_desktop_linux.sh`，说明见 [docs/PLAYER.md](../docs/PLAYER.md)。Windows 使用 bundled SQLite 与静态 libcurl + Schannel，Linux 使用系统 libcurl；GB18030 歌词解码、Jamendo SHA-1 和随机数使用纯 Rust/系统 API 实现，文件定位在 Windows 使用 Shell 接口、Linux 使用 `xdg-open`。macOS 原生入口仍按本文档构建。

## 构建与运行

安装 Rust 稳定版和 Xcode 命令行工具。在仓库根目录运行下面的命令。

~~~sh
cd native
cargo test --locked
./build.sh
open ../dist/rust/MusicDock.app
~~~

如需生成安装镜像和压缩包，在 native 目录运行 `./package.sh`。脚本会在 `dist/rust/` 生成当前架构的 DMG、ZIP 和 SHA256SUMS.txt。

应用使用本地临时签名，未进行 Apple 公证。双击启动即可。首次运行时需要在新窗口中重新登录音乐平台。桌面版与浏览器版使用同一份曲库，任一版本对歌曲或下载目录的操作都会反映在另一版。

## 功能与数据

- 播放界面复用 web 目录。动态背景和歌词跟随原播放器，曲库与搜索只渲染视口周边的歌曲。筛选、播放列表与全选使用全部匹配项。
- Rust 负责多源搜索、公开歌单、歌词、试听、分段读取、标签、封面、下载队列和数据库。macos.m 负责接入 AppKit 与 WebKit，提供窗口、文件选择、拖放、保存面板和独立的平台会话。
- 默认曲库位于 ~/.musicdock/library.db，默认下载到 ~/Music/MusicDock。保留 MUSICDOCK_HOME 与 MUSICDOCK_MUSIC_DIR 配置。已有数据库中的 save_dir 优先。测试时请同时设置两个变量并使用独立目录。
- 下载并发为 1 至 4，重启后生效。内存保留全部活动任务和最近 30 条结束记录。搜索结果及歌词使用 SQLite 临时表，分别保留 1 小时和 6 小时，会话结束后清除。
- 本机服务只监听回环地址，使用每次启动随机生成的访问路径。平台窗口不能调用播放器桥接接口。命令行参数 --serve 用于调试，会输出带会话权限的本机网址，请勿对外分享。
- 第三方站点的可用性会变化。扫码只打开官方登录页。导入操作只传递规范化的公开歌单编号，不传递平台凭据。

## 回归检查

~~~sh
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
~~~

上述 Rust 用例使用临时数据库、原版示例音轨和回环地址提供的测试数据，不需要平台账户。原有 Python 测试仍可通过项目根目录的 python -m pytest -q 运行。

tests/interaction.js 提供 500 首曲库、132 条搜索结果、100 项下载队列的界面回归场景。在独立的空白测试环境内加载播放器后执行，会改变测试页的列表、播放和队列状态。输出中 filter 的三组时间依次表示脚本、脚本加布局、输入到下一次动画帧回调的耗时，单位为毫秒。界面计时需使用相同的浏览器、窗口尺寸和硬件设置。
