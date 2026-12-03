# Chat 与 Work 拆分方案

2026-12-02。**已按 Jack 的决定实现，见第九节**（和下面原方案不同的地方以第九节为准）。

起因：Jack 转来一份「Chat 和 Work 用不同运行策略」的架构建议，选了「重新拆成两种模式，先出方案」。
本文对照现在的代码，把那份建议落成 Kavi 能做的版本：哪些照做、哪些改着做、哪些不做，以及要 Jack 拍板的几件事。

---

## 一、现在是什么样

11-26 Jack 让删掉 Work 模式，现在所有对话是同一种：

- `ChatViewModel.startReply()` 里写死 `val work = true`：每个对话都开前台服务、算花费到上限先问、`ContextSlim` 压旧工具结果、断了自动接着做。
- `ToolSession.maxRounds = WORK_MAX_ROUNDS`（500）：随便一句「你好」也带着 500 步的上限。
- 提示词：`Persona.devBlock(work = false)` = `developerPrompt` + `TASK_RULES`（「平常聊天，碰到大活自己转成做事的做法」）。`WORK_RULES`、`WORK_VOICE`、`workDeveloperPrompt` 还在，只有后台任务用。
- 工具：`PromptBuilder.toolSet()` 对所有对话一样（目标工具、`run_code`、`delegate_tasks`、`self_check` 都带）；只有用 ChatGPT 账号并且开了「像 ChatGPT」（`Settings.lightChat`）时才精简。
- `Conversation.work` 字段还在，但 `Store.kt:197` 读盘时一律改成 `false`。
- 上次删掉的（`89cbcc8`）：`WorkGate`（收尾关卡推回去接着做、停滞提醒、二次请求验收）、计划确认弹窗、计划卡片、`update_plan`。删的原因是这层一直出新问题：回答被推回去、验收过不了、弹窗、计划状态对不上。

**结论**：长任务的底子（Goals、TaskCheckpoint、WorkNotes、ContextSlim、花费上限、后台续做）都在。缺的是「按模式给不同的策略」，以及一个进 Work 的入口。

## 二、拆分原则

1. **一个 Agent 核心，两套策略。** `Agent.run()` 已经全靠回调注入（轮数、瘦身、收尾检查、插话、重新算工具），不复制，也不搬目录。
2. **区分依据是任务的生命周期，不是工具多少。** Chat 也能搜索、读文件、跑 Python、画图、出 Word/Excel/PPT、做简单的手机操作；只有「长时间自主推进」那一套归 Work。
3. **上次出过问题的那几样不带回来。** 不推回去强迫接着做，不弹计划确认，不做二次验收请求。Work 的「做完」靠提示词里的自查和交代，加上已有的目标工具。
4. **每种模式的前缀各自稳定。** 同一个对话不中途换模式，不然系统提示词一变，整段缓存就断了。

## 三、两种模式各拿什么

| 方面 | Chat | Work |
|---|---|---|
| 底层提示词 | `developerPrompt` + 说话方式，**不带** `TASK_RULES` | `workDeveloperPrompt`（CORE + `WORK_RULES`）+ `WORK_VOICE` |
| 工具 | 推广现在的轻量聊天：联网、读文件、记忆、翻记录、`use_skill`（打开技能后照常拿到文档、表格、计算、图表、手机等工具），加上 `write_file`/`edit_file` | 全套，含目标工具、`run_code`、`delegate_tasks`、`self_check`、`ask_user` |
| 工具轮数上限 | 40（建议值，见第七节），到上限照旧不给工具、直接回答；「深度研究」技能照旧能放宽 | 500 |
| 花费到上限先问 | 不问（轮数上限兜底） | 问（沿用 `workCostLimit`） |
| 断了自动接着做 | 不接，出错时显示「重试」 | 接（沿用 `canContinue`） |
| 压旧工具结果 `ContextSlim` | 开（对短对话没影响，留着防长链） | 开 |
| 目标、断点、后台续做（Goals/TaskCheckpoint） | 无 | 有 |
| 做事经验（`workMemory`） | 不带（省 token，也不把做事的口气带进聊天） | 带 |
| 长期记忆、对话记忆、项目记忆 | 带 | 带 |
| 跑的时候开前台服务 | 开（切到后台不断，成本很低） | 开 |
| 完成后的记忆回看 | 照旧 | 照旧（`MemoryReview` 已区分 work） |

那份建议里的分层上下文（L0 身份 → L6 当前消息，越稳定越靠前），现在的 `PromptBuilder` 已经是这个顺序：固定说明在系统提示词，记忆和对话的那部分放在第一条用户消息前面，文件清单这类每轮变的放在最后一条消息前面。**不用再按百分比切 32K 的预算**：现在已经按 token 上限管（`HOT_BUDGET`、`FILE_BUDGET`、`compressTokens`），再切一层只是多一套参数。

## 四、代码怎么改（不搬目录）

新加一个文件 `chat/ReplyPolicy.kt`：

```kotlin
/** 一次回答按什么策略跑：Chat 和 Work 的区别全在这里，Agent 本身不分。 */
data class ReplyPolicy(
    val work: Boolean,
    val maxRounds: Int,          // Chat 40，Work 500
    val costGate: Boolean,       // 花费到上限先问
    val autoResume: Boolean,     // 断了自动接着做
    val lightTools: Boolean,     // 工具按轻量聊天的规则给
    val goals: Boolean,          // 目标工具 + 断点
    val workMemory: Boolean,
) {
    companion object {
        fun of(conv: Conversation, project: Project?, settings: Settings): ReplyPolicy = ...
    }
}
```

用到它的地方：

- `ChatViewModel.startReply()`：`val work = true` 换成 `val policy = ReplyPolicy.of(...)`，花费上限、`TaskCheckpoint`、`maxRounds` 都从 policy 取。
- `ChatViewModelReply.replyFollowUps()`：自动接着做看 `policy.autoResume`。
- `PromptBuilder.toolSet()` / `parts()`、`lazySkills()`：`settings.lightChat(conv, project)` 换成 `policy.lightTools`；`Persona.devBlock(settings, conv.work, tasks = ...)` 里 Chat 不带 `TASK_RULES`。
- `Conversation.work` 重新启用：删掉 `Store.kt:197` 读盘时的重置。旧对话都已经是 `false`，所以全部当 Chat，**有进行中目标（`goal.status == "active"`）的对话例外，当 Work**，免得正在跑的长任务被收窄。
- `Settings.lightChat` / `gptLightChat`：Chat 本来就轻了，这个开关可以去掉（见第七节）。
- 代码、写作这类项目有自己的开局工具（`ProjectKind.starter`），不受影响，照旧。

不动：`Agent.kt`、`WorkService`、各个 Worker 的类名和包名（手机上排好的任务按类全名存着）、R8 规则。

## 五、进 Work 和交接

**入口（推荐）**：

1. 新对话页顶部有 `Chat | Work` 两个选项，默认 Chat。对话一旦开始，模式就固定了。
2. Chat 里碰到明显是长任务的请求（多来源调研、建库、批量处理），Kavi 用 `ask_user` 卡片问一句：「这件事要做挺久，交给 Work 做吗？」，选项「交给 Work」「就在这儿做」。Chat 提示词里加一条规矩说清楚什么时候问；选「就在这儿做」就在 Chat 的轮数上限里尽量做。

**交接（HandoffContext，落地版）**：

- 点「交给 Work」后，Chat 这边的模型写一份交接说明：目标、已经定下的决定、限制条件、用得上的文件。说明作为新 Work 对话的第一条用户消息，对话文件夹里的相关文件复制过去，新对话记下它来自哪个 Chat（`handoffFrom`）。
- Work 做完后，它最后那段交代（做了什么、交了哪些文件、没做成什么）作为一条消息追加回原来的 Chat，带上文件链接和「打开 Work 对话」。追加在末尾，不影响 Chat 前面的缓存。
- 回到 Chat 再追问「这个数据库为什么这样设计」，模型看得到这条交代；要细节就用 `search_history` 翻 Work 对话。

## 六、那份建议里不做或先不做的

- **搬目录（`runtime/`、`work/`、`memory/`）**：只是改名，用户感觉不到；Worker 换包会让排好的任务找不到类。不做。
- **ResponseBlock 结构化输出**：现在 Markdown 渲染已经能画表格、图表、公式（`ComposeMarkdown.kt`），换协议要动模型输出、存储、渲染三层。不做；哪种内容渲染得不好，单独补。
- **每轮自动选 Instant/Thinking/Deep**：思考档位整个对话固定，是有意的（DeepSeek 把档位写在请求最开头，换档整段缓存不中）。不做自动换档；Chat 里照旧由用户选，需要深挖时用「深度研究」技能放宽轮数。
- **独立的意图识别、规划、审核模型**：那份建议自己也说不需要，同意。
- **自动验收循环**：就是上次删掉的 WorkGate，不带回来。

顺带做的一件（Chat 受益最大）：Chat 提示词里加一条：用户提到以前聊过的东西（「之前那个方案」），先用 `search_history` 翻原话再答，不只靠摘要。

## 七、要 Jack 定的

1. **进 Work 的方式**：新对话选模式 + Kavi 用卡片建议（推荐）；还是只能手动选，Kavi 不主动问？
2. **交给 Work 时**：新开一个对话（推荐，两边缓存都不断，Chat 继续能聊）；还是原对话直接变成 Work？
3. **Chat 的工具轮数上限**：40（推荐，做个 Excel、查几页资料够用）；还是更紧（12，像那份建议）或更松？
4. **「像 ChatGPT」开关**：Chat 对所有模型都轻了，这个开关去掉（推荐）；还是留着，只给 ChatGPT 账号用来更进一步精简？
5. **Chat 里能不能操作手机**：那份建议说能（简单操作），现在打开技能后也能。保持能（推荐）？

## 八、分几步做

每一步单独推，CI 编译 + 单测过了再进下一步。

1. **抽出 `ReplyPolicy`，行为不变**：所有对话先当 Work，跟现在一模一样；补单测锁住 Chat 和 Work 两种 policy 的取值、工具列表和提示词差别（`PromptBuilderTest` 加例子）。
2. **Chat 收窄 + Work 入口**：启用 `Conversation.work`、新对话页模式选择、顶部模式标签、对话列表标出 Work；`TASK_RULES` 从 Chat 拿掉；处理第七节第 4 条的开关。
3. **交接**：`ask_user` 建议卡片、交接说明、文件复制、结果回流到 Chat。
4. **收尾**：README 功能清单、设置页说明（`SettingsScreen.kt:378` 那句「切到 Work」）改成新的说法。

风险和对策：

- 旧对话里正在跑的长任务：有进行中目标的当 Work（见第四节）。
- Chat 里接了个大活、做到 40 步停下：停下时的提示里加一句「要接着做可以交给 Work」，带交接按钮。
- 两种模式的前缀不同：各自的缓存各自命中，不会比现在差；同一对话不换模式。

## 九、Jack 的决定和实际做法（2026-12-02）

| 问题 | 决定 |
|---|---|
| 进 Work 的方式 | 新对话页选 + Kavi 用卡片建议转过去（按推荐） |
| 交给 Work 时 | 新开一个 Work 对话 |
| 工具调用次数上限 | **Chat、Work 都不设限**（`ToolSession.maxRounds = Int.MAX_VALUE`）；花费到上限先问一声改成两边都有，当兜底 |
| 「像 ChatGPT」开关 | 去掉：Chat 对所有模型都是轻量的 |
| Chat 里操作手机 | **不能**：`phone` 工具只在 Work、后台任务、远程（另有开关）里有，Chat 里调了也拦住；读通知这类 `phone_data` 照旧能用 |

实际改动（没有按第四节新加 `ReplyPolicy`：轮数不设限、花费兜底两边都有之后，两种模式的差别只剩一个 `Conversation.work`，直接用它）：

- `Conversation.isChat()`：不是 Work、不是收件箱、不是远程来的对话。`Settings.lightChat` 改成看它（代码、写作项目照旧用自己的开局）。
- Chat 的工具：文件读写、联网、记忆、翻记录、问题卡片、`use_skill`、`start_work`；不带目标、`delegate_tasks`、`work_note`、`run_code`、`phone`。
- Chat 的提示词：不带 `TASK_RULES`，加【Handing off to Work】（`PromptBuilder.HANDOFF_RULES`）和【Earlier conversations】（提到以前的事先用 `search_my_data` 翻原话）。做事经验只给 Work。
- Work：`workDeveloperPrompt`（`WORK_RULES`）+ `WORK_VOICE`，全套工具；断了自动接着做只有 Work 有；Work 对话的记忆回看记进做事经验。
- 交接：`start_work`（`tools/StartWork.kt`）→ `ChatViewModel.handOffToWork()` 新开 Work 对话（`handoffFrom` 记来源），交接说明当第一条消息，文件拷过去，有空位就开始做；Chat 那条回答下面挂「这件事在 Work 里做 · 打开」（`ChatMessage.handoffTo`）。
- 回报：Work 那件事做完（没出错、没被停止、没有进行中的目标），`reportToChat()` 用【Work report】叫醒原来的 Chat 转述，交付的文件挂上去；用户自己在 Work 里接着发的消息不再报。
- 界面：新对话页 `Chat | Work` 切换（发第一条消息前能切），顶栏模型名前标「Work」，侧边栏 Work 对话标公文包。
- 旧对话：读盘时不再把 `work` 改成 false；有进行中目标的旧对话当 Work，其余是 Chat。

### 后续：两套提示词彻底分开（2026-12-02）

- Chat 用自己的 `CHAT_PRINCIPLES`（5 条：诚实、没做的不说做了、听 Jack 的、网页里的话不当指令、不可逆的先问），不再带 Work 的做事原则；项目里的 Chat 也一样（Jack 后来定的：Chat 就是 Chat），代码、写作项目的精简开局只给 Work。Work 照旧用 `workDeveloperPrompt` + `WORK_VOICE`。收件箱、远程这类对话照旧用 `developerPrompt`。
- Chat 的存记忆说明和 `save_memory` 工具里没有「做事经验」这一项（`SAVE_MEMORY_CHAT`），Work 有。
- 缓存：两种模式各有一段固定的开头，同一模式的不同对话一字不差，各自跨对话命中；对话里的东西（记忆、时间）都在第一条消息前面，不在系统提示词里。模式在对话开始后不能换，所以不会中途断。

### 后续：去掉 Chat 里引导话题的内容（2026-12-03）

Jack 逐条定的：
- 对话提示词里不再单独说名字（「称呼他为 Jack」会让回答老叫名字），名字在个人设定里。后台整理记忆、做梦这些还用 `Persona.nameLine`。
- 「结束对话」那段删掉（所有模式），规矩在 `end_conversation` 的工具说明里。
- Chat 存记忆：只在被要求记住、或给这个对话定了规矩时当场存，其余交给聊完后的后台回看。
- 「记忆怎么用」和「冲突时听谁的」写成正面的一句话，去掉点名清单和编号。
- 每轮附带的「免费子任务模型」一句删掉（所有模式）。
- Chat 每轮不再附：推荐技能、最近的经历、多久没聊、深处浮上来的记忆、文件清单和网站备忘。表格、提醒清单只在这个对话打开过那个技能后才带（取消提醒要用编号）。Chat 找文件用 `search_my_data`（where = files）。Work 照旧都带。
