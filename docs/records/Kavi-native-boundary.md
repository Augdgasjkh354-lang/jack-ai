# Kavi 自研替代：第一条可验证边界

**结论**：能自研。先把确实移植的实现、原样内容和构建依赖移出，再单独判断哪些 Kavi 自写的交互也值得重新设计。不需要重写模型服务、对话数据库或整个 App。本次交付是可独立编译、可接入真实 Agent 做离线对照的原型，不是已经去掉 Mika 的安装包。

基线：[jack-ai · b9035a4](https://github.com/Augdgasjkh354-lang/jack-ai/tree/b9035a4a608deda6a1393edfee610651a96860dd)，2026-12-16。以下路径相对该提交。未改生产源码、Gradle、APK、授权、线上站点、用户文件或已有归属说明，未访问真实账号、手机或付费模型。

## 1. 实际边界

不能只靠搜索一个名字估工作量。以下数字是文件/编译引用数量，不是原创比例、运行次数或耗时。

- `settings.gradle.kts:17` 和 `app/build.gradle.kts:131` 使 app 直接依赖 `:mika`。该模块含 93 个生产 Kotlin 文件（11,653 行，含注释、空行和 Kavi 适配），另有 1 个 AIDL、4 个 Kotlin 测试文件。不能算成 93 份原样复制；例如 PhoneServices 是宿主适配，ShizukuStart 在来源记录中标明为 Kavi 自写。
- app 的生产 Kotlin 有 27 个文件出现完整包名，其中 22 个显式使用相关符号，5 个只在导入行写到该包名（BrowserDiff、JackBrowser、JackBrowserDownloads、JackBrowserExtras、JackBrowserTabs）。只写在导入不等于没有推导类型或间接依赖。测试另有 8 个文件直接引用。
- 对同基线 devDebug 的 `com/jack/ai` 编译产物按二进制字符串扫描，136 个 class 含该命名空间；65 个只找到其中的 OperatingPace。原因之一是 Settings 的参数类型进入构造函数和 copy 等签名。一个 Kotlin 文件可生成多份 class，不能用 136 减 27 来算遗漏。
- 还有不需要导入模块的移植：`chat/LeakedToolCall.kt`、`data/phone/Terminal.kt`、部分终端资源、使用知识、原生程序及其构建链。相反，扑克玩家名 Mika 不是依赖。CrashLog 里有辅助进程包名前缀过滤，属于诊断接线。
- 根 README 第 122 行仍写 36 个 App；以实际资源和 `third-party/mika/README.md` 后部的更新记录为准。旧记录开头写未移植浏览器，是描述第一批，后面另有浏览器移植且代码已链接。

| 领域 | 当前真实依赖 | Kavi 已有部分 / 应保留边界 |
|---|---|---|
| 手机操作与屏图 | :mika 内的手机宿主、连接与辅助进程、虚拟屏、读屏质量、控件编号与手势节奏、屏图，共 78 个 Kotlin 文件（含共用类及适配；按目录归类）。Manifest、AIDL、R8 亦有引用 | Kavi 的工具入口、用户允许列表、敏感操作拦截、接管与停止不是要丢掉的功能。未授权或后台不可用不得悄悄改用主屏。回归需真实手机。 |
| 浏览器 | cap/web、core/cap/web 共 11 个 Kotlin 文件，负责本地 CDP、标签匹配、元素融合和探测、网络记录、节奏与拦截提示 | Kavi 自有浏览器页面、脚本、工具和提取适配。保留标签隔离、同站约束、锁屏与接管行为；测试普通网页、跨框架、无痕与失败降级。 |
| 登录 | core/oauth 两个文件和 core/cap/mcp 一个文件。ChatGptAuth 使用 PKCE、回环回调；McpLogin 还使用授权发现、换令牌、续期和凭据结构 | Kavi 自有令牌保存、服务路由、额度与模型客户端。保留已登录状态、旧字段、并发单飞续期、撤销和认证失败边界。改造时只用假服务，不能双跑真实换令牌或续期。 |
| 沙箱与终端 | 模块内一个 RootfsExtractor，加上模块外的 Terminal、终端桥和资源、运行程序、构建脚本、首次安装下载的系统包 | 保留各对话工作区、命令确认、离线约束、超时清理和用户终端。替代前验证安装、升级、卸载和旧目录回退，不碰用户现有安装。 |
| 内置知识 | 实际有 50 份 App 文档（49 份上游来源，另有 Kavi 的剪映）、29 份网站文档、7 份引用附件。AppUsageNotes 把包名、域名和元数据转成提示及策略 | 10 份 App 文档含谨慎操作策略，BOSS 直聘另有只用主屏、退出登录提示。先把约束提成 Kavi 独立策略，用真实授权的独立资料重写内容，不能删文档后让策略回落到无限制默认值。内置知识不能覆盖用户笔记。 |
| 对话与任务 | LeakedToolCall 明示移植。Agent 对插话、ContextSlim 对历史压缩、StopReport、Failover、Routines、Skills、TaskCheckpoint 等主要是思路引用，不等于整套聊天、定时或存储内核依赖上游 | 先替换实际移植的正文识别。保留 Kavi 的流事件、工具调度和确认、Chat / Work、回放校验、Token 与缓存统计、旧记录和防重。没有理由仅为换来源而改变这些语义。 |

**参考思路另列**：PhoneCollect、PhoneWheel、PipInput、ScreenOcr、PhoneEach、PhoneTools 的批量和流程、PhoneExam、FileLibrary、Secrets、ScheduleTools、Design 与 SettingsScreen 的列表等也有来源说明。若目标是连相似的体验或思路也重做，应从 Kavi 用户任务和实测重新定义；不能靠改包名、删注释、替换署名来完成。清单按仓库现有归属和显式引用整理，不证明所有历史来源均已发现。

## 2. 第一块自研：工具请求误写到正文

模型可能把形似工具请求的文本写进普通回答。它可能是错误，也可能只是用户要看的示例。**正文绝不授权执行工具**。本次只做识别与纠正策略，不把其中参数解析成执行请求。

- 新代码和测试在 `app/src/nativePrototype/`，该目录未注册为 Android 源码集。现有 Agent 默认仍用原实现；补丁 `agent.patch` 只在编译副本上演练。没有线上影子流量或观察期写入。该补丁要和新实现一同使用，不能单上。
- 独立依据：Kavi 自有 Agent 的调用契约、既有测试、编译产物的公开签名，以及提供商发布的格式说明。没有把原检测器源码当实现模板。沿用旧的 find / before / retry / NOTICE 与 toolNames 的源级接口，**不是二进制热替换**。Kotlin 常量内联和 Compose 插件产生的字段需要随应用重编。
- 先区分行内代码、围栏、缩进、引用、部分显式示例和普通 JSON，再识别已注册的精确工具名及标记结构；返回位置、名称和能否纠正，不返回参数。候选只检查最后一轮、没有真实结构化调用且工具可用的情况。正文中误写的完整标记仅沿用原入口至多一次纠正，纠正消息不带该标记里的参数；截断或不完整且已能识别名称的样例只提示。这里的纠正次数不包括真正执行工具后开始的新轮次或上层独立策略。
- 对完成时的可见正文、lastRound 和 onFinish 做一致性核查。旧 Agent 在二次误写后改了可见正文，却没有更新 lastRound；BackgroundWork、Routines、ParallelTools 和 BrowserChat 等会读取它。候选同步该值。改写的终态不当作原样回答重放。
- 不新增网络、密钥、日志、数据库或权限。修正涉及传回模型的内容，**可能改变这类异常轮次的上下文前缀**；未测真实命中率或计费，不保证收益。正常结构化工具事件仍由原分支负责。

**格式依据**：[DeepSeek 工具调用](https://api-docs.deepseek.com/guides/tool_calls/)、[DeepSeek V3](https://huggingface.co/deepseek-ai/DeepSeek-V3/blob/main/tokenizer_config.json)、[V3.1](https://huggingface.co/deepseek-ai/DeepSeek-V3.1/blob/main/tokenizer_config.json)、[V3.2 DSML](https://huggingface.co/deepseek-ai/DeepSeek-V3.2/blob/main/encoding/encoding_dsv32.py) 与 [Qwen3 的公开模板](https://huggingface.co/Qwen/Qwen3-32B/blob/main/tokenizer_config.json)。裸短式是 Kavi 旧回归样例的兼容要求，不是声称提供商保证这种格式。识别符仅用于诊断，实际工具只认结构化事件。

## 3. 已测结果与反例

离线 Kotlin/JVM，基于 b9035a4 的已编译宿主，候选移除原检测器与 Agent 字节码后重编真实 Agent.run；输入为合成 StreamEvent，不是手机、供应商实网、付费请求或完整 APK。

| 检查 | 实际结果 |
|---|---|
| 自研识别器单编 | 通过；不需要 Android、:mika 或宿主类，使用 Kotlin 与现有 JSON 库 |
| 去掉 :mika 运行时的原型子集 | 28/28，通过 Agent、旧识别器接口契约和 3 组新回归；仍需 Kavi 自有宿主类，不是整个 App 能去掉 :mika |
| 加入现有宿主依赖及 DeepSeek 回放 | 32/32，包含上面 28 项；不能加成 60 项。未运行全项目 Gradle/CI |
| 额外对照 | 每版 11 组 × 4 种分片（1、3、7 字符及整段），每组分片结果一致。两版这些正文样例均执行 0 次工具；真实结构化事件另由 AgentTest 验证 |

| 合成模型固定重复同一段输出 | 旧版模拟请求数 / 可见行为 | 候选模拟请求数 / 可见行为 |
|---|---|---|
| 短式、JSON 包装、DSML 完整误写 | 每组 2 次，替换提示 | 每组 2 次，替换提示 |
| 围栏、行内示例、引用行 | 每组 2 次，错误改写 | 每组 1 次，原样保留 |
| 普通 JSON、名字只匹配前缀 | 每组 1 次，原样 | 每组 1 次，原样 |
| 缺尾部、明确 length 截断、DSML 缺结束标记 | 每组 2 次，改写提示 | 每组 1 次，改写提示 |
| lastRound 和可见终态不一致 | 9 / 11 组 | 0 / 11 组 |

对照共 80 → 56 次**模拟**请求；这仅是特意选择的边界样例，不是实际节费比例。另覆盖百万字符前缀、过大参数、深嵌套、工具未注册、修正请求不重带正文参数。无手机 FPS 或实网延时主张。

**还不能直接切主链**：分类器不是完整 Markdown 或所有供应商的协议实现。裸短式、无引号的说明文字、未写出完整名称的半截、多个调用、未覆盖方言、跨行内联标记等仍可能歧义。候选对载荷最多检查 32,768 个 UTF-16 代码单元（不是字节），JSON 深度上限 32；超界不据此删除历史。只在轮末处理，原有 onText/onRound 回调可能先看到瞬时标记，思考字段也不做清洗；未解决流中途中止、原始文本和真工具调用混排、所有 URI/HTML 文本及全部后台回执路径。下一步在离线多方言语料和工作流检查点中验证，视实测误差再决定是否切换。

## 4. 迁移顺序与回退

1. **先收回宿主数据类型和策略**。Settings.phonePace 存取在 Models.kt:536 / Store.kt:845、959，保留旧键名、枚举值、默认和异常值行为，仅在调用边界转换；同步拆出使用知识元数据的保护策略，不先删知识。旧版本应仍可读取同份设置。
2. **低风险组件并行验证**。上述正文识别器和独立知识先做离线对照；浏览器先做只读识别、页面数据与工具签名，再替换输入、连接层。对照只能双读无副作用数据；禁止双发工具、模型或真实网页动作。
3. **数据与授权单独验收**。屏图在 files/screenmaps，Backup 允许备份；用版本化读取器在副本验证旧图、空图、损坏文件、升级和回退，不覆盖原件。连接器的旧 oauth 凭据结构、ChatGPT 独立加密存储、登录回调和撤销逐一兼容。不能为测试导出旧密钥或回放真实登录。
4. **最后处理设备能力和原生分发**。主屏、后台、接管、取消和权限撤销要分真实设备验证。手机配对与辅助进程用到的状态不进备份，不为替换自动重新授权。沙箱先验证可复现构建及系统包来源和维护方式，再验证隔离、旧文件目录、用户终端及资源释放。新旧实现故障切换时，结果未知的操作停止待核实，不双跑。
5. **退役必须看最终产物**。在全量测试、Debug/Release、R8、真机、备份还原和回滚均通过后，检查包名、资源、原生二进制、下载 URL、Manifest、AIDL、R8、CI、教程与设置。确认新的能力合格后才移除模块。原型回退只需不应用补丁；这次没有需要转换的数据。

## 5. 来源、署名与构建清单

以下按仓库记录归类，非法律意见。本次未删除任何许可；即使将来运行时不再依赖，历史贡献与仍分发的第三方文件也应分别核对。

- Mika：仓库 `third-party/mika/{README.md,FILES.txt,LICENSE,NOTICE,THIRD_PARTY_NOTICES.md}`；APK 的 `assets/licenses/mika/`；设置 BackgroundPhoneSection 保留许可说明。Apache-2.0，Copyright 2026 wangzan101。记录涉及 ebb0e44、0091d2d、9fbbc89、8bc745e、65c65b0、148fb78 等不同来源版本，不能只按最早一版清点。ShellContext 的 scrcpy 归属另计。
- 沙箱：`third-party/mika-sandbox/` 的来源、补丁、构建脚本和哈希；libmikarun.so 为 Mika 启动器，libproot.so、libproot_loader.so 属于 PRoot，另有 talloc。分开核对 Apache、GPL、LGPL 和随包对应源码；不能因换启动器就删其他许可证。APK 的沙箱许可位于 `assets/licenses/mika-sandbox/`。首次下载的系统包由 Mika 指定提交提供，不随 APK；它也要有独立可复现来源、完整性校验和维护策略。
- 终端：xterm.js、addon-fit 属 MIT 许可，核对 `assets/terminal/LICENSE-xterm.txt` 与终端桥来源。Shizuku 等其他第三方依赖也不是 Mika 本体。以手写安全协议或密码算法替代成熟库并不等于更安全。
- 构建：`.github/workflows/check.yml:57` 跑 :mika 调试测试；`build.yml:121,128,159–170` 处理原生哈希、发布测试及对应源码。另有 app/build.gradle.kts、app/proguard-rules.pro、主/商店 Manifest、CrashLog。退役时把相关回归迁到新实现，不能直接删测试任务或停止核对原生文件。
