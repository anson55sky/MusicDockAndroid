# CODE REVIEW 报告（2026-12-23）

按 `dev-expert` 代码审查规范，对本次「锁屏播放 / 滑动切歌 / 后台重试」改动及关联模块做逻辑扫描。

## 扫描范围

- 安卓：`PlaybackService.kt`、`MainActivity.kt`、`LocalApiServer.kt`、`LocalSongs.kt`、`player.js`
- iOS：`Player.swift`、`MusicDock.swift`、`Sources.swift`、`Library.swift`

## 发现并已修复的问题

| 级别 | 位置 | 问题 | 修复 |
|---|---|---|---|
| 严重 | `PlaybackService.onStartCommand` | 控制 action（上一首/下一首）在服务未前台时直接进入，Android 8+ 会触发前台服务超时崩溃 | 先 `startForeground` + 唤醒锁再 dispatch |
| 严重 | `PlaybackService.requestAudioFocus` / `release` | `abandonAudioFocusRequest` 新建了不同的 `AudioFocusRequest` 对象，与申请时不匹配，可能导致焦点无法释放 | 保存 `focusRequest` 字段，释放时传同一对象 |
| 警告 | `PlaybackService.updateMetadata` | 快速切歌时多张封面异步回写，旧封面可能覆盖新封面 | 增加 `coverSeq` 序号，丢弃过期回调 |
| 警告 | `PlaybackService.ensureForeground` | 首次重试 1000ms 起，叠加系统延迟可能超过 Android 12+ 的 5 秒前台窗口 | 改为 300ms 起指数退避（300/600/1200/2400ms） |
| 警告 | `player.js` 暂停事件 | 切歌瞬间 `pause→play` 直接停前台服务，造成服务反复启停冲突 | 暂停延迟 400ms 再停，期间若恢复播放则取消 |
| 警告 | `iOS Player.publish` | 进度回调里 `self.tab == 0` 才刷新，切到搜索/曲库页后锁屏进度冻结 | 去掉 tab 限制，每 0.4s 刷新 `MPNowPlayingInfoCenter` |
| 建议 | `iOS Player.publish` | 锁屏缺封面 | 补 `MPMediaItemPropertyArtwork` |

## 剩余限制（非 bug）

- 锁屏画面由系统绘制，安卓/iOS 都不允许 App 在锁屏上注册自定义「上下滑动」手势；已用锁屏媒体控件按钮 + 耳机线控实现锁屏切歌，App 内播放页支持上下滑动
- 后台保活依赖厂商电池策略；部分国产 ROM 极深度冻结仍需用户把拾音加入电池白名单
- 免费 Apple ID 签名 7 天过期，与播放逻辑无关

## 验证

- 安卓：`./build-local.sh assembleDebug` 编译通过，零错误
- iOS：`xcrun swiftc` 核心测试通过 + `xcodebuild` 模拟器构建成功
- JS：`node --check player.js` 通过

## 二轮审查（真机反馈「点播放出第一个声音就没了」）

| 级别 | 位置 | 问题 | 修复 |
|---|---|---|---|
| 致命 | `PlaybackService.requestAudioFocus` | 播放服务主动 `requestAudioFocus(AUDIOFOCUS_GAIN)`，与 WebView/Chromium 内置的音频焦点管理冲突，刚出声就被系统判定焦点丢失而暂停 | 移除服务侧主动抢焦点与焦点监听，交给 Chromium 自行管理；只保留 MediaSession + 前台服务 + 唤醒锁 |
| 警告 | `MainActivity.queryAudioPlaying` | 自检查询失败时回调 false，可能误判「已停止播放」而停掉保活服务，导致后台断播 | 查询失败保守返回 true，仅明确收到 `"false"` 才停服务 |

### 本轮新增

- `/api/update`：查询 GitHub 最新 Release，6 小时缓存 + 8 秒超时 + 失败静默，对比 `Config.VERSION`
- 前端 `checkUpdate()`：发现新版本弹窗，提供「立即更新」（打开 Release 页）与「暂不更新」（记住忽略版本）
