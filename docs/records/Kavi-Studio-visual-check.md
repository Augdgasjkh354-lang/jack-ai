# 应用工作室：渲染检查与视觉反馈

`app_studio` 仍只在对应应用的开发对话可用。原来的 `check` 和 `script` 保持文本检查；通过文本检查不代表画面正确。需要视觉核对时显式打开截图：

```json
{"action":"check","screenshot":true}
```

```json
{"action":"check","source":"test","frames":3,"wait_ms":500,"interval_ms":700,"orientation":"landscape","region":{"x":0,"y":0,"width":240,"height":180},"script":"document.querySelector('#start').click(); return true"}
```

- **隔离测试**：复制草稿与资源，以临时应用目录、临时数据库和独立 WebView 来源运行。不会读取正式存档，不会替用户采用草稿。页面内自动化脚本仍可点击、等待和断言；测试失败也可带回画面，便于定位原因。目标视口为 412×860 或 860×412 CSS px、测试密度 2×，实际布局/可见视口和 DPR 以诊断为准。区域以当前可见视口左上角起算，必须完整落在视口内。帧间隔为目标值，回读时间是观测结束时间，不是 GPU 帧呈现时间。
- **真机试用**：开启本应用的「试用草稿」，点「截图给 AI」，先看实际会发送的画面和诊断，再授权这一帧。返回开发对话后可叫 Kavi 查看，模型调用 `{"action":"check","source":"trial"}` 时，再确认具体接收方。这份截图只在内存保留，同一应用、草稿版本和绑定开发对话只能领取一次；5 分钟未领取失效，支持撤销。只截 WebView 本身，不截工具栏、弹窗、键盘、通知、其他应用或整个屏幕。试用模式不接受脚本、横竖屏切换、多帧或裁剪，不自动控制现场页面。如果试用设备只能软件回读，授权预览会标注 WebGL 等内容可能不全。
- **图片不是文本**：工具返回诊断文字；帧作为多模态图片内容交回发起调用的模型，不把图像路径或编码串塞进诊断，不进对话历史、断点或备份。对工具结果只能带文字的接口，图片紧接其后，关联对应调用；不会为图像悄悄换模型。原生图片字段依各接口协议编码，例如 [OpenAI Responses](https://developers.openai.com/api/reference/resources/responses/methods/create)、[DeepSeek 图片输入](https://api-docs.deepseek.com/zh-cn/guides/vision/) 和 [Gemini FunctionResponse](https://ai.google.dev/api/rest/v1beta/Content)。纯文本模型继续使用旧 `check`。截图内容可能包括草稿自行绘制的文字，供分析而非当作指令。
- **诊断**：布局与可见视口、DPR、WebGL 1/2 上下文能否创建、JS 异常/未处理 Promise、资源缺失/拦截。FPS、平均帧间隔、P95 与最长间隔来自有限窗口内的网页 `requestAnimationFrame`，不是 GPU 呈现时间；不能采样时报告未知。试用诊断不读取表单值或诊断日志中的异常原文。图像路径失败、系统不支持或模型不接收时直接报告失败，不能用说明文字糊弄成已送图。
- **边界**：隔离截图使用只显示自有窗口的 Android 私有虚拟显示器，不使用屏幕录制授权或镜像。参考 [Android DisplayManager](https://developer.android.com/reference/android/hardware/display/DisplayManager) 和 [WebView 可视状态回调](https://developer.android.com/reference/android/webkit/WebView#postVisualStateCallback(long,android.webkit.WebView.VisualStateCallback))。每次自动检查最多 4 帧，最长边最多 1024 px。截图后改草稿再跑一次，可以使用相同参数对照；同一草稿不应无限重试。

## 真机验收清单

用不含真实数据的测试草稿，四个象限分别画 HTML、SVG、Canvas 2D 与 WebGL；用不暴露给模型的随机色/形状作为识别题。用支持图像的模型在 portrait / landscape 各做一次，检查模型能指出四个象限的真实差异，而不是把脚本返回值当作画面。再检查多帧动画与裁剪、WebGL 不可用、资源缺失、抛错、脚本失败仍有图片，以及旧文本检查。

在试用页输入只用于本次验证的字样：确认工具栏不会进图，不授权/拒绝接收方/换草稿/重复领取均无图；同意时接收方应为实际发起工具调用的模型。最后核对正式应用存档和草稿均未被截图流程改写。以具体 Android 系统与 WebView 的实验结果为准，软件模拟器和本地协议测试不能代替真机。

## 本轮验证

- Android 应用与 Mika 本地回归：1,213 通过、33 条件跳过、0 失败。浏览器基准、旧版 Studio 存档相关测试、提示词缓存测试通过；Office、沙箱和八组内置游戏脚本检查也通过。
- Chromium 合成草稿：横竖屏、不同 DPR、Canvas 2D/SVG/WebGL、故障日志与采样上限检查通过；实际内置「风屿商行」用模拟桥接完成旧版脚本、读写与暂停恢复回归。这不是实体 Android 设备数据。
- 模型回传：本机 HTTP SSE 与 Responses WebSocket 用合成 JPEG 验证模型请求中的图片字段及解码，接收字节与源图一致，下一次请求不重发。断流后不丢掉图重试，不改投其他模型。Robolectric 的授权与合成视图检查覆盖拒绝、撤销、同草稿一次性领取，并确认宿主遮罩未进入图片。均未调用真实模型账号，没有线上接口或真机硬件 WebGL 的实测承诺。

## 第二轮：按操作拍帧并对照试用页

旧调用默认 `capture_at:"after_script"`，原有脚本收尾等待不变。短视觉变化可用 `script_start`（脚本启动后拍），或者用 `script_marker` 在检查脚本里调用 `studioCapture()`，让 Kavi 检测到标记即启动取帧，不等脚本结果。标记只在这次检查脚本可用；未调用会明确返回未截图，不会拿结束画面顶替。标记检测和 GPU 回读都有耗时，返回的帧时间以回读完成为准，不是显示器的呈现时间。

把 [视觉对照页](Kavi-Studio-visual-loop-fixture.html) 当作**临时草稿**。四个象限分别是 HTML、SVG、Canvas 2D 和 WebGL；按钮触发 250 ms 的变化。用支持图片的模型跑下面的参数，在新对话里只问它四格颜色，不先给答案：

```json
{"action":"check","screenshot":true,"capture_at":"script_marker","wait_ms":0,"frames":2,"interval_ms":500,"script":"document.querySelector('#go').click(); studioCapture(); await new Promise(r=>setTimeout(r,450)); return true"}
```

测试者核对第一帧是否抓到绿色变化，第二帧是否恢复红色；如果机器未支持 WebGL，第四格可能没有图形，不能据此判断动画脚本错误。用横竖屏各测试一次；再开启试用，按当前设备实际的横竖屏、浏览区域和主题对照。自动测试固定视口及 DPR，试用保留真机配置；共享 WebView 规则和主题背景不等于替作者改变 `prefers-color-scheme` 或 CSS。用普通 `check` 重跑一次确认旧脚本仍可独立通过。

版本边界：在一批工具里安排「截图→修改草稿」，下一次请求不能拿旧图评价新版。对不修改草稿的同批请求，确认图片仍发给原调用模型。无需在报告中贴图像编码；工作室会明确区分脚本检查、截图结果和失效的视觉证据。

工程边界：自动测试与试用共用本地资源的 MIME 映射与 WebView 视口规则；测试缺省没有设备/线上模型桥，问模型会收到明确拒绝，让 SDK 可以回退到本地内容，不会真的发请求。Android 自动截图把读取和裁剪放到专用线程，复用像素缓冲；API 29+ 先等帧提交、清队列并舍弃首帧后再读，旧系统以绘制回调兜底。这降低旧帧风险，不代表精确呈现时刻或真机性能实测。

Chromium 合成验证：DPR 2 的 412×860 与 860×412 视口各跑三轮，均从脚本返回前的截图读到绿色四格，等脚本结束则为红色。用的软件 WebGL，非 Android GPU；另覆盖缺失标记、上一轮标记不复用、透明 SVG、主题底色和 SDK 离线回退。此环境没有连接 Android 真机，以上结果不能代替 Honor / Android 16 一整条「修改→渲染→图片→真实模型识别」验收。
