# P03 — 私有离屏渲染面（Android 内置浏览器）

[P03-android-browser-surface] Agent 驱动一个**没人看**的后台 tab 时，给它的
WebView 一个**私有的离屏渲染面**，让 Chromium 真的合成帧，从而让页面自己的
`requestAnimationFrame` / CSS 动画 / 计时器挑战继续推进。

不伪造、不越权：不 patch 页面里的 `visibilityState` / `focus` / `rAF`，不用 alpha=0，
不需要 `SYSTEM_ALERT_WINDOW`、Shizuku，也不碰物理屏和 `vdisplay`。

## 为什么需要

`requestAnimationFrame` 由合成器的帧时钟驱动。一个不在任何窗口里的 WebView
收不到 visible 信号，Chromium 把它当作隐藏页：动画、过渡、rAF 计时的动作全部冻结。
于是「等 N 秒再点」这类挑战、canvas/验证码动画、懒加载渐显内容在自动化下永远不动，
`wait_for_dom_stable` 超时，模型看到的是一个「卡住」的页面。

JS 伪造 visibility / focus 改变的是页面**读到**什么，没有任何合成器在工作，帧依旧不发生
——而且那正是「自动化里成功、真浏览器里失败」的篡改。

## 方案

复用 `HeadlessRenderHost` 已经验证过的原语（截图用），但**持续**一段时间：

```
WebView ──addView──> FrameLayout ──setContentView──> Presentation
                                                       │
                                        PRIVATE VirtualDisplay
                                        (OWN_CONTENT_ONLY, 无权限)
                                                       │
                                            ImageReader(丢帧)
```

- WebView 真的被 attach 到一个系统会合成的窗口，所以 `document.visibilityState`
  变 `visible` 是**真的原因**；
- Presentation 窗口 `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`：页面里 focus 的
  `<input>` 绝不可能弹起真机 IME，也不可能吃到按键；
- 虚拟显示 `OWN_CONTENT_ONLY`（无 `PUBLIC`）：只有本 app 能往里画，用户看不到；
- ImageReader 的帧被 `acquireLatestImage()` 立刻 `close()` **丢弃**（不转 Bitmap）：
  目的是帧时钟，不是像素。不读的 ImageReader 队列满了会反过来卡住生产者，所以必须排空。

## 什么时候允许（`BrowserSurfacePolicy`）

纯逻辑、可 JVM 单测，`BrowserSurfacePolicyTest` 逐条钉住：

| 条件 | 结果 |
|---|---|
| 动作正在跑（+ 3s 宽限）| 绑定 / 保留 |
| 有人在看这个 tab（`isUserWatching`）| 立刻释放，且绝不绑定 |
| WebView 已被别人 parent（sheet 挂载中）| 不抢 |
| app 在后台 | 释放，不绑定（后台窗口没意义，API 33+ 也不鼓励）|
| 用户 Takeover | 释放，不绑定 |
| tab 关闭 / 被回收 / renderer 死 | 释放 |
| 同一进程已有别的 tab 占着 | 本 tab 退回旧行为（headless，不炸页面）|
| 截图进行中 | 先释放（见下）|
| 私有显示被 ROM 拒绝 | **fail closed**：释放、记录、最多重试 3 次后停用 |

上限：一次绑定最长 **20s**（`MAX_BINDING_MS`），动作结束后保留 **3s**（`GRACE_MS`），
单边最大 **4096px**（`MAX_EDGE_PX`），补帧上限 **30fps**（`FRAME_RATE_HZ`），
整进程**一个**渲染面（单 binding 槽）。

「动作结束」不是漂移：`end(tabId)` 起 3s 定时器，`GRACE_MS` 到点即释放；
`MAX_BINDING_MS` 是硬上限，即使 agent 连续动作也会先断再重绑。

## 与截图的关系（`BrowserWebViewLease`）

两条路径都要把 WebView parent 到私有 Presentation 里，而
`HeadlessRenderHost.capture` 对 `webView.parent != null` 直接返回 null。
所以截图路径先调 `BrowserRenderSurface.withholdForCapture(webView)` 把面**折叠**掉，
截图仍走 GPU 路径；下一个动作再绑回来。反过来，截图在跑时动作不绑定。
两边都不会互相踩，也不会有一方拿到「空窗口」的帧。

`HeadlessRenderHost` 本身**未改动**：它的短暂 attach + 15s idle 释放 + 串行截图队列
原样保留。

## 与媒体静音边界的关系

**没有放宽任何静音保险**：

- `isUserWatching` 仍然只由 `addWatcher/removeWatcher`（`ui/browser/BrowserWebView`
  挂载 + app resumed）驱动，渲染面**不**增减 watcher；
- 渲染面把 `userVisible = isUserWatching` 交给策略，人一看就撤；
- `mediaPlaybackRequiresUserGesture = true` 不变，`HeadlessMediaScript` 不变；
- 真渲染面恰恰是「真能出声」的前提，所以这条边界守得更严，而不是更松。

## 可读状态（绝不假装成功）

`BrowserRenderSurface.status()` / `statusLine()`：

```
surface: attached
surface: off(idle)
surface: off(user_visible) — a human host shows this tab
surface: off(failed) — createVirtualDisplay returned null (3 failure(s))
surface: unsupported — private display unavailable (3 failure(s))
```

动作结果里只加两类行：
- **被拒绝**（非 idle / 非 capture 的 stop，或已停用）→
  `surface: failed — … (no off-screen surface: animation-gated content may not advance)`；
- `wait_for_dom_stable` 且面已挂上 → `surface: attached (private off-screen render surface …)`。

idle / capture 不加噪。日志 TAG：`BrowserRenderSurface`，包含每次 attach 的尺寸/dpi/前后台、
每次 release 的 held/frames/contentConfirmed，正常路径应当看到
`visual state confirmed on tab N after K frame(s)`。

## 需要真机验证的部分（重要）

代码路径全部编译通过（`browser` 包整体对着真实的 `android-all` framework 编译），
纯逻辑与其接线（37 个断言）在本机 JVM 全绿；但下面这些**只能真机**确认，
它们依赖真实的 `VirtualDisplay`/`Presentation`/Chromium 合成器：

1. **真的出帧**：日志里 attach 后出现 `frame(s)` 且 `visual state confirmed`。
   若某些 ROM 允许 `createVirtualDisplay` 但 Presentation 不合成，Frame 计数会停在 0，
   此时策略仍然安全（动作照常跑，只是退回旧行为），但 P03 无效。
2. **rAF 真的推进**：用一个自测页
   （`requestAnimationFrame` 累加计数 + 3 秒后点亮按钮）跑
   `navigate → wait_for_dom_stable`，对比「不加渲染面」的旧行为。
3. **不吃焦点/不弹 IME**：页面里有 autofocus `<input>`，动作期间真机键盘不得弹出。
4. **所见即真机屏**：动作期间物理屏、`vdisplay` 后台屏内容都不受影响；app 的 Activity
   不失去前台状态。
5. **收尾**：动作结束后 3 秒内日志出现 `released tab N (idle: grace expired)`；
   切到后台立刻出现 `(app_background …)`；打开 browser sheet 立刻出现
   `(user_visible …)` / `addWatcher` 后的释放；Takeover 立刻释放。
6. **与截图共存**：`screenshot` 期间日志出现
   `render surface folded for a GPU capture`，且截图仍是 GPU 路径（`gpu capture ...`）。
7. **被拒绝的设备**：若日志出现 `private render surface disabled for this process`，
   该结果文本会带 `surface: failed/unsupported …`，模型据此不应报告挑战完成。
8. **内存/温度**：连续 10 分钟 agent 动作后 `dumpsys meminfo` 无持续增长，
   `dumpsys SurfaceFlinger` 里没有多于一个 `minis-browser-surface-*`。

## 已知限制 / 未验证风险

- **一次只服务一个 tab**。并发 agent 动作在第二个 tab 上退回旧（无面）行为。
  这是有意的资源上界；要放开需先有按设备的帧预算。
- **`MAX_EDGE_PX = 4096`**：全页截图那种被拉伸到几万 px 的视图不会建面（截图本来就
  走软件路径）；极端大 viewport（>4096px 物理）该 tab 不建面。
- **后台不渲染**：app 切到后台立即释放。若某个挑战必须在后台推进，本方案不覆盖
  （那需要 FGS + 常驻显示，代价与风险都大得多）。
- **ROM 兼容性**：部分 OEM 限制第三方 `VirtualDisplay`；此时 fail closed 并如实报告，
  不是「已完成」。是否在特定机型上成立只由真机日志决定。
- **`FLAG_NOT_FOCUSABLE` 的副作用**：页面拿不到键盘焦点（这是刻意的），
  依赖 `:focus` 样式的视觉键位测试在离屏面里可能表现不同；`type` 动作本身用 JS 注入
  值，不受影响。
- **帧率上限 30fps** 是折中：只跑一个计数器的挑战足够，60fps 精度的动画会变粗糙。
  面只存在于动作窗口内，用户看不见，所以这不影响任何被看到的渲染。
- **未改动 `HeadlessRenderHost`**：它的 700ms settle / 15s idle 释放语义保持不变；
  本方案只是在它之前「让路」。
- **3 秒一次的 live preview**（`captureLiveSnapshot`，软件 draw）在面已挂上时
  是对一个已 attach 的 view 做 `draw(canvas)`：不崩、不走 GPU，但画面是**面的尺寸**
  （= viewport），不是 sheet 容器的尺寸。用户真在看 sheet 时面早已释放，所以正常路径
  上碰不到；若做真机回归请顺手确认这一格拼图（缩略图正常）。
- 真机未跑过（本环境无 SDK/真机）：以上 1–8 全部是**待验证项**，不是结论。

## 改动文件

新增：
- `browser/BrowserSurfacePolicy.kt` — 何时绑定/释放、尺寸与帧率上限、可读状态文案（纯逻辑）
- `browser/BrowserRenderSurface.kt` — 私有 VirtualDisplay + Presentation + drained ImageReader，
  app 前后台/trim memory 钩子、宽限与硬上限定时器、失败熔断
- `browser/BrowserWebViewLease.kt` — 渲染面与 GPU 截图对同一个 WebView 的仲裁（纯逻辑）
- `browser/BrowserSurfacePolicyTest.kt`（23 断言）、`BrowserWebViewLeaseTest.kt`（6）、
  `HeadlessSurfaceWiringTest.kt`（12，源码级守卫）
- 本文档

修改：
- `browser/BrowserUseManager.kt` — `execute()` 前后 `beginRenderSurface/endRenderSurface`；
  截图前 `withholdForCapture`；`addWatcher` 时释放；`applyViewport` 前释放；
  tab id/takeover 由 pool 注入；结果里带可读状态行
- `browser/BrowserTabPool.kt` — 建 tab 时注入上下文；Takeover/HandBack 传播；
  `releaseTabResources` 先摘面再 destroy；init 里安装前后台跟踪
- `test/.../HeadlessGpuCaptureWiringTest.kt` — 断言由「那一行 if (gpu)」改为
  该行 + 新增的 fold 调用（旧断言的字符串被本次改动合法改变）

**未改动**：`HeadlessRenderHost.kt`（截图宿主原样，15s idle 释放 / 串行队列 / 700ms settle
保留）、`HeadlessMediaScript.kt`、`BrowserActionGuard.kt`、`BrowserWebView.kt`、`BrowserSheet.kt`、
manifest、任何 gradle 依赖。