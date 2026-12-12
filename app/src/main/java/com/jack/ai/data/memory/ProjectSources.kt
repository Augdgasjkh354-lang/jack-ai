package com.jack.ai.data.memory

import com.jack.ai.data.Conversation
import com.jack.ai.data.SafeFile
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 只记写入方式和对话编号。标题在当前项目内查，删除或迁移对话后不再展示。 */
@Serializable
internal data class ProjectSource(
    val kind: Kind,
    val conversationId: String? = null,
    val at: Long = System.currentTimeMillis(),
) {
    enum class Kind { MANUAL, CHAT, REVIEW }
}

internal data class ProjectNote(val text: String, val source: ProjectSource?) {
    fun matches(query: String, projectId: String, conversations: List<Conversation>): Boolean =
        query.isBlank() || text.contains(query, ignoreCase = true) ||
            conversation(projectId, conversations)?.title?.contains(query, ignoreCase = true) == true

    fun conversation(projectId: String, conversations: List<Conversation>): Conversation? {
        val id = source?.conversationId ?: return null
        return conversations.firstOrNull { it.id == id && it.projectId == projectId }
    }
}

/** 记忆正文仍是可手改的 Markdown。单独保存按文件顺序排列的来源，不复制文字，不放进提示词。 */
@Serializable
private data class Sources(val fingerprint: String, val rows: List<ProjectSource?>)

internal object ProjectSources {
    fun file(memory: File) = File(memory.parentFile, ".project-sources.json")

    private fun fingerprint(memory: File, text: String) = MessageDigest.getInstance("SHA-256")
        .digest((memory.parentFile!!.name + "\n" + text).toByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun read(memory: File, text: String): List<ProjectNote> {
        val index = file(memory)
        // 文件被直接编辑、从旧备份恢复或移到另一个项目时，不凭位置猜测出处。
        val sources = if (text.isBlank() || !index.isFile) null else runCatching {
            Json.decodeFromString(Sources.serializer(), index.readText())
                .takeIf { it.fingerprint == fingerprint(memory, text) }
        }.getOrNull()
        return ChatMemory.items(text).mapIndexed { i, item -> ProjectNote(item, sources?.rows?.getOrNull(i)) }
    }

    fun save(memory: File, previous: List<ProjectNote>, origin: ProjectSource?) {
        val index = file(memory)
        // 来源是辅助信息。空间不足时保留已写好的正文，丢弃旧索引。
        runCatching {
            val text = ChatMemory.read(memory)
            val old = previous.associateBy { it.text }
            val rows = ChatMemory.items(text).map { item -> if (item in old) old[item]?.source else origin }
            if (rows.none { it != null }) index.delete()
            else SafeFile.writeText(index, Json.encodeToString(Sources.serializer(), Sources(fingerprint(memory, text), rows)))
        }.onFailure { index.delete() }
    }
}
