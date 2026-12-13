# 第六轮｜熄屏执行能力、系统边界及浏览器验收

适用范围：Kavi Android，基线 `925bf20`，`minSdk 26 / targetSdk 35 / compileSdk 35`，WorkManager 2.10.0。下文依据代码路径和平台文档，不是实机结果。**有机会继续 ≠ 能准时启动 ≠ 能在进程死亡后重做**。没有 Android 真机时，所有锁屏时长、待机电耗、网络可用率、厂商行为、系统回调及 WebView 表现都标为未测。构建、JVM 测试和桌面浏览器矩阵另列。

## 今晚交给 Kavi，明早应当看什么

| 工作 | 锁屏、切应用之后 | 中断后的安全边界 |
|---|---|---|
| 模型生成、长推理 | 已开始的网络请求可随受保护的任务继续；断网、Doze、服务配额和服务端超时仍会中断。不能从没有 token 推断已经失败 | 看最近落盘的回答、调用状态和已知开销。请求可能已送达时，先核对供应商结果与计费；不把丢失响应当成免费失败，也不承诺断点续接 SSE |
| Work、多步任务、目标 | 以步骤/轮次为界，执行条件允许才能继续。等待用户确认不是正在计算 | 只从通过恢复策略和重放保护的检查点继续。外部操作、支付或提交结果不明先确认；没有服务端幂等凭据时不能保证严格一次 |
| 搜索、阅读公开页面 | 优先走 `WebTools` 的 `web_search / read_webpage`，网络允许时不依赖 UI 绘制。网站需要交互或登录时会受限 | 搜索与获取新页面不等于重建原标签页。不要把有副作用的链接改作 HTTP 重试；不能替用户完成登录 |
| 内置浏览器 | 打开、读取、等待或抽取网页可尽力进行；页面 JS、定时器、跨源帧和渲染进程没有后台保证。锁定或 Kavi 不可交互时，拒绝新的点按、输入、上传、截图等操作 | 返回原页检查登录状态及操作结果。已发出的请求/站点脚本不能撤销；发现页面未变化也不自动补点。没有承诺冻结整页网络或禁止网站自行运行脚本 |
| 文件下载 | 原生 HTTP 数据传输不要求网页持续绘制。网页生成的 blob 仍依赖原标签页及渲染进程；仅有服务通知不能使它变成独立下载 | 仅在同进程且支持断点并能核对对象和偏移时接续。进程重启不靠把临时链接、Cookie、无痕内容另存进恢复队列来重建下载。写入失败需检查已保存文件，不冒充成功 |
| Python、沙箱 | 本机 Python 由 `PyRunner` 串行执行，依赖宿主进程；Linux 沙箱还要求设备架构、运行环境和工作目录就绪。工具自身超时仍有效 | 不恢复解释器栈、子进程或内存变量；取消协程不保证原生代码瞬间停止。先检查文件和外部副作用，再决定能否重新开始 |
| Office 生成 | 本地生成无需保持 WebView 活跃；仍需足够空间、可运行的进程及资源 | `FileRender` 先暂存、同步，再替换目标。替换后目录同步失败要核实已写文件；断电耐久性不能由 JVM 突然退出实验推定 |
| 定时任务、例行流程 | 系统调度给的是运行机会，不是准点或无限后台许可。网络、授权、配额或省电限制可能延迟 | 重启、升级、错过触发时先对照本轮执行记录。已完成的外部操作不因新一轮调度而自动重发 |
| 用户开启的远程连接 | 仍是客户端拉取，不是推送或云端接力；空闲退避、系统休眠可能延迟新消息 | 不把暂时失联解释成任务失败。未部署新服务、未把执行权或数据自动交到另一台机器 |

**耗电原则：** `BackgroundPolicy` 把本机执行和联网分开判断；移动网络开关实际依据系统是否标为计费网络（不等价于蜂窝类型）。已充电、剩余电量、系统省电及温控会影响决策。持续工作不等于关闭热保护。短期 CPU 唤醒锁不保网络、不保进程、不亮屏，也不能替代进度检查。未启用远程、没有任务时，与主动开启的远程拉取、定时计划分开测量；没有真机电量记录就没有“零耗电”结论。

## Android 版本边界

| 设备系统与生效条件 | 工程约束及核验重点 |
|---|---|
| 8–9（API 26–28） | [后台执行限制](https://developer.android.com/about/versions/oreo/background)与[前台服务变更](https://developer.android.com/develop/background-work/services/fgs/changes)：后台不能自由常驻，启动前台服务后要及时展示通知并升前台；8 起需通知渠道，9 起目标应用需前台服务权限。受限档的具体效果依厂商而定 |
| 10–11（29–30） | 29 起可读[热状态等级](https://developer.android.com/reference/android/os/PowerManager#getCurrentThermalStatus())，不是实际温度。30 起有[退出历史](https://developer.android.com/reference/android/app/ApplicationExitInfo)，不是无限日志；缺记录、API 不支持或原因冲突都不能假定是系统回收 |
| 12 / 12L（31–32；目标 31+） | [后台启动前台服务](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)默认受限，只有特定例外。用户在可见界面发起与后台定时器唤起不同。精确闹钟需检查资格；不能拿闹钟绕过限制。敏感通知操作可[要求解锁](https://developer.android.com/reference/androidx/core/app/NotificationCompat.Action.Builder#setAuthenticationRequired(boolean))，旧版本也不能把通知视同身份验证 |
| 13（33） | [通知权限](https://developer.android.com/develop/ui/compose/notifications/notification-permission)被拒不代表允许省略前台通知；任务管理器仍可见相关服务，但抽屉未必显示。[活动应用→停止](https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping)结束整个进程且无清理回调；已安排的作业、闹钟仍可能到来，不等于用户同意复跑 |
| 14（34；目标 34+） | 必须匹配[前台服务类型和权限](https://developer.android.com/develop/background-work/services/fgs/service-types)。`dataSync` 覆盖实际数据获取、传输、本地文件处理等，不是给任意常驻计算的通行证；`remoteMessaging` 不能冒称通用保活服务。目标 33+ 多数新安装默认拿不到[精确闹钟特殊访问](https://developer.android.com/about/versions/14/changes/schedule-exact-alarms)，设备迁移后也要复查。[用户发起数据传输作业](https://developer.android.com/develop/background-work/background-tasks/uidt)只可评估用于真实、可见发起的传输，不是本轮实现的模型执行器 |
| 15（35；Kavi 目标 35） | [同类型时限](https://developer.android.com/develop/background-work/services/fgs/timeout)：后台 `dataSync` 在 24 小时内累计 6 小时，按应用同类型共享，不是每任务、每个服务各 6 小时。用户将应用带回前台会重置计时。预算耗尽可拒绝启动；收到 `onTimeout(startId, fgsType)` 只有几秒退出，必须迅速 `stopSelf()`，不能靠重启续命。`BOOT_COMPLETED` [不能直接启动 dataSync](https://developer.android.com/about/versions/15/behavior-changes-15#boot-completed-restrictions)。[设置中强行停止](https://developer.android.com/about/versions/15/behavior-changes-all#enhanced-stop-states)进入 stopped 状态并取消待定 intent；用户重新启动后可能补发开机广播，不是新的任务授权 |
| 16（36，含当前目标） | [作业运行配额](https://developer.android.com/about/versions/16/behavior-changes-all)收紧，与前台服务并行的作业也可能消耗配额。[WorkManager 长任务](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running)不能规避 JobScheduler 限制。与上行的前台服务时限是两套机制，不把原生 HTTP 流量一概当成 JobScheduler 作业 |
| 17（37，前瞻兼容性） | [按设备内存实施的限制](https://developer.android.com/about/versions/17/behavior-changes-all)需单独验证，不把一部手机的结果推广到全部型号。重点复测多标签页、沙箱、Office 与多任务争用；本轮 SDK 35 构建不是 API 37 真机证明 |

所有支持版本都要区分“刚熄屏”和[深度休眠、应用待机](https://developer.android.com/training/monitoring-device-state/doze-standby)。未充电、静置、熄屏后可能进入 Doze，网络会被暂停、部分唤醒锁被忽略、普通闹钟和作业推迟到维护窗口；[资源限制](https://developer.android.com/topic/performance/power/power-details)还受待机分组和设备厂商影响。不要为了做出 8 小时结果要求用户持续亮屏、定时返回应用、伪造服务类型或永久持锁。[唤醒锁最佳实践](https://developer.android.com/develop/background-work/background-tasks/awake/wakelock/best-practices)

**退出判断不能倒推意图。** 划掉最近任务、活动应用停止、系统设置强停、系统回收和应用升级分别验收。`REASON_USER_REQUESTED` 还可能来自最近任务操作，旧版本还可能涵盖升级；`ApplicationStartInfo.wasForceStopped()` 是 35+ 启动时的额外信号，不是所有中断的真相。退出历史不全时应说明不确定，不能自动重放。明确用户停止优先于自动恢复偏好。

## 内置浏览器：哪些是代码保证，哪些必须实测

1. `KaviApp` 追踪处于恢复态且允许交互的 Kavi 窗口；`BrowserCdp` 同时检查屏幕与系统锁，`BrowserVisit` 按操作持有可撤销的访问权。切后台或锁屏撤销旧访问，解锁后不能复活旧访问；不是靠轮询，也不是用画中画维持工作。
2. `BrowserTools` 在占用浏览器前及实际交互路径设关口。授权仅影响网页输入等敏感操作，不赋予任何新登录或文件访问权限。上传还要核对原标签、页面、导航状态与当前访问权；失效就取消，不转交给后来打开的页面。正在执行的站点脚本和在途请求无法回滚。
3. [WebView.onPause](https://developer.android.com/reference/android/webkit/WebView#onPause()) 并不保证暂停 JavaScript；[pauseTimers](https://developer.android.com/reference/android/webkit/WebView#pauseTimers()) 会影响进程内所有 WebView，不适合按标签页控制。[Chrome 页面生命周期](https://developer.chrome.com/docs/web-platform/page-lifecycle-api)说明冻结可能延迟定时器与回调，但不是 Android WebView 在某机型实际冻结的证据。[渲染进程退出](https://developer.android.com/develop/ui/views/layout/webapps/managing-webview)后必须放弃失效的 WebView，不能从新页面推断原提交结果。
4. [WebView 调试开关](https://developer.android.com/reference/android/webkit/WebView#setWebContentsDebuggingEnabled(boolean)) 是进程级；113+ 可随 debuggable 应用默认开启。审核实际体验 APK 的 debuggable 标志，并比较空闲、活动、退后台和重入后的调试状态，不能只看某个协程是否结束。

### 浏览器专项真机清单（未勾选均未做，使用隔离测试包与合成数据）

- [ ] 同设备记录 API、WebView 包版本、厂商系统、网络、充电和省电状态。用受控测试页分别执行纯 HTTP 获取、静态页面、定时更新页面、跨源 iframe；前台、切应用、熄屏、加锁、进入 Doze 五档记录返回、超时和实际事件次数。控件能定位不等于点击成功。
- [ ] 在定位后/派发前、首次点击后/网页响应前锁屏或切出。前者应零次派发；后者不得有第二次补点。解锁后先核实服务器计数，检查旧的嵌套脚本、等待回调不因解锁自行恢复交互。
- [ ] 两个任务并发，切换主窗口、浏览器窗口、画中画与应用锁；空闲/锁定后检查调试窗口关闭。模拟文件选择器返回前换页、刷新、切标签、原渲染器失效，核对测试附件没有交给另一页面。
- [ ] 受控下载对照：支持续传、对象变化、忽略 Range、断网和磁盘写满；对照文件摘要及最后成功偏移。另测 blob 标签关闭、渲染器被回收、系统停止，不能出现伪完成及自动重发。
- [ ] 记录一次前台/后台/锁屏的电量、网络、持锁和任务通知时间线，区分无任务与开启远程拉取。在同一测试包分别验证用户主动停止与系统资源回收，不把强停当作低内存模拟。只保存匿名计数和时间，不导出真实网址、Cookie、账户、文件正文或通知原文。

OEM 菜单因系统与地区而异，仅供手动查找，不代表 Kavi 能读出开关或保证驻留。参考：[小米/HyperOS 应用省电策略](https://www.mi.com/global/support/faq/details/KA-538010/)、[华为及部分荣耀 应用启动管理](https://consumer.huawei.com/cn/support/content/zh-cn00428704/)、[vivo 后台耗电管理](https://kefu.vivo.com.cn/robot/imgmsgData/4ec81ca5ab19401687347b14173c9608/index_1.html?t=1)、[OPPO 省电限制](https://support.oppo.com/cn/answer/?aid=SI2105920)。以设备当前设置为准；未验证的开关标未知，不要求用户一律解除省电限制。
