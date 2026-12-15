# DeepSeek 缓存：离线回放与实测验收

目标是让同一会话、同一模型、已有前缀的正常续接尽量逐次达到 **95%**；不把首轮、状态变更、失败或未知藏进平均值。这里没有模型调用和账号数据。

## 两种证据，不混用

- **离线结构证据**：拿同一份合成可复现工作流分别跑基线与候选，截取请求构造结果（只用合成数据）。固定模型、思考模式、工具顺序/定义、消息打包、温度及其他参数；记录第一处结构差异和此前稳定的消息段。按序覆盖 Chat 本地/远程、Work（带工具）、冷首轮、连续小增量、断线重连、打开技能、触发旧工具结果压缩。结构变化只能定位客户端差异，不能证明从那里起服务端全部未命中。
- **服务端实测**：只在另获预算与账号授权后，按预先分组逐条记录供应商最终 usage；无请求/响应正文、授权头、令牌、对话标题或账号标识。落盘规则看 [DeepSeek 官方说明](https://api-docs.deepseek.com/zh-cn/guides/kv_cache/)：后续请求须完整匹配已落盘前缀单元，写入有延迟，闲置会过期，且尽力而为。某些 A+B→A+C 直到第三次才命中的案例是预期现象。API 实际版本以官方价格页及可辨认的回包信息记录，不用相同的别名猜测版本。

记实际命中输入为 `H`，实际未命中输入为 `M`；只有 `prompt_tokens == H + M > 0` 且两项均明确可用，才评估此测试的 `H >= 19*M`。1,000 个未命中需至少 19,000 个命中。请求失败/超时和回包无有效 usage 分开，都不算达标。统计页可以显示只知 `H` 的样本，但这里使用更严格的双字段交叉校验。不能把已知输入加权比率当作逐条达标率。

### 旧 Work 工具压缩的反例

固定基线 `58d4f86`，在 JVM 用真实 [ContextSlim](../../app/src/main/java/com/jack/ai/chat/ContextSlim.kt) 和 Sources 处理合成结果。六条各 9,000 字符时总计 54,000，未改旧结果；第七条追加后 63,000，越过 60,000 上限，最早的一条被改写，总计降至 55,033。反事实仅以每条开头 1,120 字符代替全部工具结果，六/七轮共 6,720/7,840 字符，原有六条保持字节相同。

随后用 DeepSeek 官方通用 V4 文本分词器对同一套合成角色标记渲染整体分词：

| 样本（第六次 → 第七次） | 第七次文本 tokens | 最长共同 token 前缀 | 前缀占比（仅结构） |
| --- | ---: | ---: | ---: |
| 基线，触发真实压缩 | 34,173 | 38 | 0.1112% |
| 固定预览，反事实 | 4,928 | 4,229 | 85.8157% |

基线是在 JVM 调用真实代码，固定预览是独立对照，**未证明候选代码这样收纳、答案质量等价或服务端命中变高**。甚至这个不改早期结果的对照也低于 95%。不能为数字截掉任务所需结果；有价值的是减少重写，而不是单纯缩短或填充历史。

合成输入的构造方式：system 写“合成试验。下面是工具采集的公开式示例文本，只用于测试上下文形状。”；user 写“归纳示例中的时间、样品编号和观察结果。”；第 `i` 条工具文本以“记录 NN：合成样品蓝色。日期为虚构，观察均以编号归类。\n”（NN 为两位数 i）重复并截到 9,000 字符。模拟请求按 `[role]\n正文\n` 逐条拼接后整体分词；第七次只追加第七条，调用实际 `ContextSlim.slim` 或使用固定预览对照。合成渲染不是 API 的完整内部模板。

### 本轮纳入的范围

原样回放先限定在可确认的 DeepSeek 官方直连路径、同一模型、带工具的思考请求。最终内容与本地展示用累计内容分开解释：元数据仅记录现有文本的边界和校验，不复制推理正文。被编辑、截断、取消或无法确认来源的回合，不按精确回放处理；旧数据不回填。远程运行附加状态仍按当前授权取得，不靠缓存重放。

工具定义稳定不等于继续授权执行。Kavi 触顶时同时移除工具定义以阻止调用，部分停止逻辑也依赖这个状态。本轮不把现有预算约束替换为只靠服务端 `tool_choice:none`；需先有独立的本地执行门，再验证备用路由和实际收益。

长结果另用 [ContextSlimTest](../../app/src/test/java/com/jack/ai/chat/ContextSlimTest.kt) 对比首次生成可回读预览：合成样本中全文仍可逐字读回、证据链接保留、旧前缀不必回写。未证明答案等价，没有默认改变任何工具结果；后续仅对有明确回读能力且通过任务质量对照的只读工具采用。

## 不联网的合成验收

复制下面整块到终端；不下载依赖、不发请求。替换合成列表的方式是把参数 `<脱敏JSONL>` 放在 `python3 -` 后面，格式和每条示例相同。`id` 是合成/脱敏的**尝试**编号而非任务编号；重试要用新 ID，不重复计同一份流式累计 usage。组名在看命中结果前定好；生产试验至少将组进一步按模型版本、Chat/Work 和压缩前后分开。

```sh
python3 - <<'PY'
import json, sys
from collections import defaultdict

def natural(n):
    return type(n) == int and n >= 0

def classify(row):
    u = row.get("usage") or {}
    h, m, p = (u.get(k) for k in (
        "prompt_cache_hit_tokens", "prompt_cache_miss_tokens", "prompt_tokens"))
    if not all(map(natural, (h, m, p))) or p == 0 or h + m != p:
        observed = None
    else:
        observed = (h, p)
    if row.get("outcome") != "ok":
        return "失败", observed
    if observed is None:
        return "未知", None
    return ("达标" if h >= 19 * m else "低于95%"), observed

rows = [
    {"id": "cold-first", "group": "冷首轮", "outcome": "ok", "usage":
     {"prompt_cache_hit_tokens": 0, "prompt_cache_miss_tokens": 20000, "prompt_tokens": 20000}},
    {"id": "warm-exact", "group": "热续接", "outcome": "ok", "usage":
     {"prompt_cache_hit_tokens": 19000, "prompt_cache_miss_tokens": 1000, "prompt_tokens": 20000}},
    {"id": "warm-extra", "group": "热续接", "outcome": "ok", "usage":
     {"prompt_cache_hit_tokens": 19000, "prompt_cache_miss_tokens": 1001, "prompt_tokens": 20001}},
    {"id": "warm-unknown", "group": "热续接", "outcome": "ok", "usage":
     {"prompt_cache_hit_tokens": 19000, "prompt_tokens": 20000}},
    {"id": "warm-timeout", "group": "热续接", "outcome": "timeout"},
    {"id": "bad-usage", "group": "坏回包", "outcome": "ok", "usage":
     {"prompt_cache_hit_tokens": 1001, "prompt_cache_miss_tokens": 0, "prompt_tokens": 1000}}
]
if len(sys.argv) > 1:  # 只读事先另存的脱敏统计，不发送请求
    with open(sys.argv[1], encoding="utf-8") as f:
        rows = [json.loads(line) for line in f if line.strip()]

by_group = defaultdict(list)
seen = set()
for row in rows:
    key = row["id"]
    if key in seen:
        raise ValueError("重复的尝试编号")
    seen.add(key)
    result, observed = classify(row)
    by_group[row["group"]].append((result, observed))

for group, attempts in by_group.items():
    rs = [r for r, _ in attempts]
    known = [o for _, o in attempts if o is not None]
    p = sum(n for _, n in known)
    threshold = rs.count("达标")
    ratio = f"{100 * sum(h for h, _ in known) / p:.4f}%" if p else "未提供"
    print(f"{group}: 达标 {threshold}/{len(rs)}，未知 {rs.count('未知')}，"
          f"失败 {rs.count('失败')}，可核对 {len(known)}/{len(rs)}，已知输入加权 {ratio}，"
          f"样本严格验收 {'通过' if threshold == len(rs) else '未通过'}")
PY
```

## 可选：更准确的离线 token 边界

[DeepSeek 官方分词说明](https://api-docs.deepseek.com/zh-cn/quick_start/token_usage/) 提供独立分词器 ZIP。只在已取得该分词器的临时目录使用本地 tokenizer，记下包的 SHA-256、工具版本和渲染方式。本次实际用了官方 V4 ZIP（SHA-256 `e7310d1dafe0a86d8a5629fe78a7c763760f651db9b8682718a1781dcd6fe495`）内的 `tokenizer.json`（SHA-256 `89085f12ef79460ac5f66d1119325ddfc694b4ab209d80bbd81d35f081dc9614`），配合 Tokenizers 0.21.4 的 `Tokenizer.from_file` 与 `encode(text, add_special_tokens=False).ids`。优先使用同版本 [Flash‑1214 模型所附的分词文件](https://huggingface.co/deepseek-ai/DeepSeek-V4.1-Flash-1214/tree/main)；如果只能下载通用 V4 ZIP，就标注为 V4 文本分词近似，**不假设它和在线 Flash‑1214 服务端完全相同**。JSON 串本身不能当 API 模型提示；要比较同一种 role/tool/think 渲染，整体分词后逐 token 对比前缀，不要逐段分词后相加（连接处可能重新分词）。图片、工具协议、推理历史和服务端隐藏包装都可能产生差距；此计数不能替代 `usage`。

## 获授权后才做的实测

1. 对两版使用同一套合成任务、相同模型版本/思考档/工具集、相同质量要求。每组独立缓存前缀，固定组内顺序、记录等待间隔、随机化各组运行顺序，避免 A 版为 B 版预热。第一轮单列；安排热态追问、跨失效间隔、改变工具定义、压缩后首轮、长工具结果与并发作为不同组。不要自动发付费预热。
2. 逐次保存组、尝试 ID、结果有效与否、H/M/P、输出 token、首字延迟和是否为重试；汇总逐条 `≥95%` 的比例与最低值、未知/失败数、加权命中、首字延迟 P50/P95、任务通过率及每成功任务总费用（含预热、失败和重试）。对于缺失成本用量的尝试，明确实测成本不完整。价格按实际日期和峰谷取 [DeepSeek 官方价](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)。
3. 想主张长期统计，不要拿同一条对话的几十次追问当独立样本。以 95% 单侧置信为例，至少 59 次独立尝试零不达标，才支持真实逐次达标概率超过 95%；仍不是永久保证。预设预算上限和停止条件；若收益只表现在命中率、质量变差或每成功任务费用反而上涨，不判优化成功。
