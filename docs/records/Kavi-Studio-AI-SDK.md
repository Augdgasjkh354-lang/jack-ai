# 应用工作室：从 JavaScript 请模型给建议

独立应用全屏打开时使用 `jack.ai`（别名 `window.KaviAI`），启用游戏 SDK 后也可用 `KaviGame.ai`。不用安装外部库，不需要填写密钥。工作室自动检查、试用和不支持消息通道的 WebView 不发模型请求：`models()` 返回空列表，`generate` 可走本地逻辑。普通网页和内嵌小卡片不注入该 SDK。已安装的自制应用、复制版和改版不再走旧的 `jack.ask` 模型通道，游戏可继续使用原有本地回退；APK 随附的未经修改的游戏保留原行为。

## 从一次玩家点击开始

下面用库存和近两条**游戏事件**举例。只选玩家同意分享的字段，不把整份存档、设备信息、真实员工档案、账号或聊天记录塞进请求。外部文本要限制长度。展示文本用 `textContent`，不要当作 HTML 或脚本执行。

```js
async function askAdvisor({stock, events, prior, actionKey, output, signal}) {
  const local = () => stock < 3 ? '库存偏低，优先补货。' : '先核对需求再决定。'
  const {models} = await jack.ai.models() // 宿主让玩家勾选本次允许的模型
  const model = models.find(m => m.name === 'gpt-6-luna')
  if (!model) return local() // 不切换到另一个收费模型

  const state = {stock, events: events.slice(-2).map(s => s.slice(0, 80))}
  const messages = [
    {role:'system', content:'只根据给定库存和游戏事件提出一句建议，不执行操作。'},
    ...prior.slice(-4), // 仅取本角色已筛选的 {role,content} 对话
    {role:'user', content:JSON.stringify(state)}
  ]
  output.textContent = ''
  const call = jack.ai.generate({
    model:model.id, messages, maxOutputTokens:160,
    requestKey:actionKey, signal,
    onDelta:part => { output.textContent += part },
    fallback:local
  })
  const result = await call // 也可绑定停止按钮调用 call.cancel()
  return result.text
}
```

第一次授权决定本次打开允许看到的模型，**每次发送**还要在原生弹窗中核对内容、费用预留并确认。不要在帧循环、启动或收到失败回调时自动调用。上例的 `actionKey` 是同一个玩家动作的稳定标识，调用前生成并随待处理动作保存（例如 `crypto.randomUUID()`），双击用同一个键并禁用按钮；新动作才换键。省略时 SDK 每次生成新键，可在 `call.requestKey` 读取；它不能识别两次独立点击是否代表同一动作。应用重启后不要自动重发未决请求。

## 调用约定

- `await jack.ai.models()` → `{models:[{id,name,...}]}`。传 `id` 而不是自行拼出模型名。仅列出已配置、当前通道可用、宿主能核算预算且用户同意的模型。无可用模型或设备断网时列表为空，用自己的离线玩法。切到后台或模型配置变化会使临时授权失效；收到 `grant_expired` 后只在玩家主动点击时重新选择模型。玩家主动换模型可调用 `models({reselect:true})`。`denied` 是未授权或拒绝，不能反复弹窗。
- `generate` 接受 1–32 条消息，每条为 `{role,content}`，至少一条 `user`，`assistant` 表示先前回复，可在首条使用 `system`。内容为非空字符串。每次自行提供所需历史；不会自动读取其他角色或 Kavi 聊天。输出上限 `maxOutputTokens` 为 1–4096，默认 512。请求包不超过 48,000 个 UTF-16 码元，宿主另限字节数。请求嵌套深度最多 24（根为 0），过深在发送前返回 `invalid_request`。
- `onDelta(text)` 只用于预览。等待最终结果 `{text,json?,toolCalls,usage}`，不要执行流里的半段 JSON。`responseFormat:'json'` 要求返回 JSON 对象，读取 `result.json` 并由游戏校验字段类型、取值范围和业务约束；它不是任意 JSON Schema 保证。
- `result.usage` 是单次返回的 `{promptTokens,completionTokens,totalTokens}`，未知为 `null`，不是零。授权后 `await jack.ai.usage()` 可查本应用当日已用／预留的 `spentMicros` 和限额 `dailyMicros`，除以 1,000,000 得到元。`promptTokens`、`completionTokens` 只累计已报告用量，另有 `reportedCalls`、`unreportedCalls`（含未决、取消或服务方未报用量）。本设备安装中的限额是单应用每天 ¥2、所有工作室应用合计每天 ¥10，按 UTC 0 点（北京时间 08:00）重置；预算按宿主约束和配置价格核算，不是服务方账单，也不跨设备或重装同步。结果另含 `settledMicros`（有服务方费用回执）、`estimatedMicros`（按价估算）、`reservedMicros`（准备发送）、`ambiguousMicros`（费用未确认）和 `notSentCalls`。兼容字段 `spentMicros` 是四项金额的预算合计，不表示实付；Kavi 费用页单列工作室，不把未决预留算成已付，也不纳入常规模型的最近请求或月预算提醒。
- `requestKey`：16–80 位，首位字母或数字，其余为字母、数字、下划线或连字符。标识中不要包含敏感信息。宿主拒绝重复键，不能用它查询旧回答。
- 停止用 `call.cancel()` 或传入 `AbortSignal`。取消后立即停止交付内容，短暂等待宿主回执；宿主确认没有发送时 `possibleCharge:false`，无法确认时保留可能已计费的提示。用 `try/catch` 处理 `error.code`、`error.message`、`error.possibleCharge`。仅确定未发出的 `offline`、`unavailable` 会自动调用传入的 `fallback(error)`；它可返回字符串或 `{text,json}`，结果标有 `local:true`、`reason`，没有工具调用或远端用量。未传回退函数则抛错。`denied`、`budget`、`busy`、`duplicate`、`invalid_request` 不自动重试。断线、超时、取消或响应无效可能已计费，尤其是 `ambiguous` 或 `possibleCharge:true`；停止等待，不静默再问。丢弃未完成输出，保持本地玩法可用。

直连 [GPT-6 Luna](https://developers.openai.com/api/docs/models/gpt-6-luna) 和 [GPT-6.3 Astra](https://developers.openai.com/api/docs/models/gpt-6.3-astra) 要在 Kavi 配好相应 API 模型和密钥；ChatGPT 登录套餐通道没有此接口所需的硬输出上限，不在此列表。兼容服务需要已配置费率，并遵守输出限制；实际计费由服务方决定。

## 把旧角色建议接到新接口

旧的三参 `KaviGame.speak(actor, world, localText)` 保留原有行为。复制版和改版不再经旧接口调用模型；如需联网，在玩家明确选择后传入第四参：

```js
const line = await KaviGame.speak(actor, world, localText, {
  model: model.id, requestKey: actionKey, signal,
  filter: (actor, world) => ({name: actor.name, stock: world.stock})
})
```

`filter` 只返回本次需要且玩家同意分享的 JSON 数据，宿主仍逐次确认。没有网络或本环境没有模型通道时返回本地台词；取消、拒绝、费用未确认等错误仍要处理，不会自动换模型或退回旧的收费通道。

## 函数调用只是提案

```js
const result = await jack.ai.generate({
  model:model.id, messages,
  tools:[{name:'suggest_buy',description:'建议补货数量，不直接购买',
    parameters:{type:'object',properties:{count:{type:'integer'}},required:['count']}}]
})
const proposal = result.toolCalls[0]
if (proposal?.name === 'suggest_buy') {
  const count = proposal.arguments.count
  // canBuy 以游戏当前价格、现金、库存和容量核验；显示提案不交易。
  if (Number.isSafeInteger(count) && count > 0 && canBuy(count)) showProposal(count)
}
```

每次至多声明 8 个函数。不要按名字动态执行函数，也不要把返回值直接写进存档。**真正购买只能由玩家另按确认按钮**：再次核对提案对应的局面版本、商品、价格、数量、现金和容量，按动作编号防止二次提交；存档成功才更新游戏状态。过期、非法、未经确认或落盘失败的操作一律不生效。若要继续对话，只把已验证且允许分享的结果作为下一轮用户消息。宿主不代为执行函数，也不能替游戏保证自写交易逻辑正确。

## 账本升级说明

旧账会保留原金额、已报告用量和请求编号；无法区分原费用来源的记录列作待核实，不推断实付。新版账本写入后，旧 APK 会停用工作室联网而不是清掉去重记录；离线玩法不受影响，再用新版可继续读取。
