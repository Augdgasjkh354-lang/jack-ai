package com.jack.ai.tools

import com.jack.ai.data.isChat
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File

/** Chat 交给 Work 时界面那头要做的：新开 Work 对话、拷文件、开始做。返回新对话的标题，做不了返回 null。 */
data class WorkHandoff(val title: String, val brief: String, val files: List<File>)

/**
 * Chat 里的大活交给 Work（见 docs/Chat与Work拆分方案.md）：新开一个 Work 对话，交接说明当第一条消息，
 * 要用的文件拷过去，马上开始做；做完结果报回这个 Chat。用户在卡片上选了「交给 Work」才调。
 */
internal fun ToolSession.startWork(args: JsonObject): String {
    if (!conv.isChat()) return "这里已经是 Work 了，直接做就行。"
    val title = args["title"].text().trim().replace('\n', ' ').take(20)
    val brief = args["brief"].text().trim()
    if (title.isEmpty() || brief.length < 10) return "title 和 brief 都要写：brief 写清要做什么、做到什么程度算完、已经定下的决定和限制。"
    val names = (args["files"] as? JsonArray).orEmpty().map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
    val found = names.mapNotNull { n -> com.jack.ai.data.Workspace.safeName(n).let { File(wsDir, it) }.takeIf { it.isFile } }
    val missing = names.filter { n -> found.none { it.name == com.jack.ai.data.Workspace.safeName(n) } }
    val made = ui.startWork(WorkHandoff(title, brief, found)) ?: return "这里交不了 Work（后台或远程）。直接在这里做，或者请用户在新对话页选 Work 再说一遍。"
    succeeded.incrementAndGet()
    // 交出去了：这一轮不再调工具，说一句就收尾
    maxRounds = 0
    stopNote = "已经交给 Work 了，不要再调用工具。"
    return "已经交给 Work 对话「$made」，那边开始做了；做完结果会报回这个对话。" +
        (if (missing.isNotEmpty()) "这几个文件没找到、没带过去：${missing.joinToString("、")}。" else "") +
        "用一句话告诉用户交出去了、做完会在这里说，然后停下。"
}
