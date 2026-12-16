package com.jack.ai.data

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import com.jack.ai.data.browser.BrowserFlow
import com.jack.ai.data.browser.HistoryEntry
import com.jack.ai.data.browser.PricePoint
import com.jack.ai.data.browser.SiteNote
import com.jack.ai.data.integrations.McpServer
import com.jack.ai.data.integrations.GptApiPrice

private val LOCK = Any()
/** 设置的「读 → 改 → 写」都在这把锁里（见 [Store.updateSettings]）。 */
private val SETTINGS_LOCK = Any()
private class CachedConv(val modified: Long, val length: Long, val conv: Conversation)
/** 修复写不回时，下一次保存不能拿坏文件盖掉唯一可读的副本。只在 LOCK 内使用。 */
private val pendingRepairs = HashSet<File>()
private const val PREV_INTERVAL = 60 * 60 * 1000L

@kotlinx.serialization.Serializable
private data class RemoteHistoryFence(val epoch: String = "", val erased: Set<String> = emptySet())

/** 聊天记录和项目存成手机里的 JSON 文件，设置存在 SharedPreferences。 */
class Store(context: Context) {
    companion object {
        /** 这次启动时从副本恢复（或清空）过的文件，「文件名:prev」或「文件名:empty」。 */
        val recovered = java.util.concurrent.ConcurrentLinkedQueue<String>()
        /**
         * 设置存过一次就发出存下的那份（界面、后台任务、连接器续了令牌、通知栏断开远程，谁存的都算），按存的先后。
         * 界面手里那份跟着换，免得显示旧的。带着整份发、不让界面自己去重读：重读可能读到快速连改时中间的一份，界面会闪回去。
         */
        val settingsChanged = kotlinx.coroutines.flow.MutableSharedFlow<Settings>(
            extraBufferCapacity = 1, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
        /** 用量页列出最近多少次请求。 */
        const val RECENT_REQUESTS = 300
        internal const val WECHAT_ACTIVE = "wechat_inflight.json"
        private const val WECHAT_PENDING = "wechat_pending.json"
        const val CONV_DIR = "conversations"
        const val LEGACY_CONVS = "conversations.json"
        /** 拆分前的旧对话文件留几天。 */
        const val MIGRATED_KEEP_DAYS = 7
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,100}")
        /** 对话编号当文件名：普通编号原样用，带别的字符的换成十六进制，太长的取指纹。 */
        internal fun conversationName(id: String): String {
            val name = if (SAFE_ID.matches(id)) id else {
                val bytes = id.toByteArray(Charsets.UTF_8)
                val key = if (bytes.size <= 60) bytes else java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                "x" + key.joinToString("") { "%02x".format(it) }
            }
            return "$name.json"
        }

        /** 读过的对话（按存储目录分开），连同当时文件的修改时间和大小；只在存储锁里读写。 */
        private val convCaches = java.util.concurrent.ConcurrentHashMap<String, HashMap<String, CachedConv>>()
    }

    private val app = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val dir = context.filesDir
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    init {
        com.jack.ai.api.Net.init(app)
    }

    private fun <T> load(name: String, ser: KSerializer<T>): List<T> = synchronized(LOCK) { loadUnlocked(name, ser) }

    /** 一整段读写不让别的线程插进来（重置记忆时挪文件用）。 */
    fun <T> locked(block: () -> T): T = synchronized(LOCK, block)

    /**
     * 读一个 JSON 列表。文件坏了不闪退、也不悄悄清空：把坏文件改名留着（.corrupt-时间），
     * 换用最近一份副本（.prev）；连副本都没有才返回空列表。恢复过的文件记进 [recovered]，界面会提示。
     */
    private fun <T> loadUnlocked(name: String, ser: KSerializer<T>): List<T> =
        readList(name, ser).orEmpty()

    private fun <T> readList(name: String, ser: KSerializer<T>): List<T>? {
        val text = try {
            String(AtomicFile(File(dir, name)).readFully(), Charsets.UTF_8)
        } catch (e: java.io.FileNotFoundException) {
            return null
        }
        return decodeOrRecover(name, text, ListSerializer(ser))
    }

    /** 先确认副本可用，再原子换回。不能先挪走主文件：中途被杀，下次启动就找不到它了。 */
    private fun <T> decodeOrRecover(name: String, text: String, ser: KSerializer<T>): T? {
        try {
            val value = json.decodeFromString(ser, text)
            if (pendingRepairs.isNotEmpty()) pendingRepairs.remove(File(dir, name))
            return value
        } catch (_: Exception) {
            val f = File(dir, name)
            val bad = File(dir, "$name.corrupt-${System.currentTimeMillis()}-${System.nanoTime()}")
            val prev = File(dir, "$name.prev")
            val copy = runCatching { prev.readText() }.getOrNull()
            val restored = copy?.let { runCatching { json.decodeFromString(ser, it) }.getOrNull() }
            if (restored == null) {
                if (copy == null && prev.exists()) pendingRepairs.add(f)
                else if (f.renameTo(bad)) pendingRepairs.remove(f)
            } else {
                try {
                    f.copyTo(bad)
                    SafeFile.writeText(f, copy)
                    pendingRepairs.remove(f)
                } catch (_: java.io.IOException) {
                    // 空间不足时仍能读副本，保留原文件让下次启动再试。
                    pendingRepairs.add(f)
                    bad.delete()
                }
            }
            recovered += "$name:" + if (restored != null) "prev" else "empty"
            return restored
        }
    }

    /**
     * 原子写入（写一半断电也不会坏）。写之前把旧文件复制成 .prev 当副本，
     * 每个文件最多一小时复制一次，免得每次保存都多读写一遍。
     */
    private fun atomicWrite(name: String, content: String) {
        val target = File(dir, name)
        val prev = File(dir, "$name.prev")
        val checked = name.startsWith("$CONV_DIR/") || name in setOf("inbox.json", "routines.json", "remote_convs.json", WECHAT_PENDING) ||
            target in pendingRepairs
        if (checked) {
            // 旧版 AtomicFile 遗留的 .bak 要先接回，否则下次读会把刚写的新内容盖掉。
            val bak = File(dir, "$name.bak")
            if (bak.exists()) {
                AtomicFile(target).openRead().close()
                if (bak.exists()) throw java.io.IOException("无法恢复旧副本：$name")
            }
        }
        if (target !in pendingRepairs && target.exists() && System.currentTimeMillis() - prev.lastModified() > PREV_INTERVAL) {
            // 副本也要整份替换，不能在复制中途把旧的截断。
            val tmp = File(dir, "$name.prev.tmp")
            try {
                target.copyTo(tmp, overwrite = true)
                tmp.renameTo(prev)
            } catch (_: java.io.IOException) {
                // 副本写不进去不挡住正常保存。
            } finally {
                tmp.delete()
            }
        }
        if (checked) {
            // AtomicFile.finishWrite 可能仅记录刷盘或改名失败；确认写成后才能更新缓存或清理任务断点。
            SafeFile.writeText(target, content)
            pendingRepairs.remove(target)
            return
        }
        val af = AtomicFile(target)
        val stream = af.startWrite()
        try {
            stream.write(content.toByteArray(Charsets.UTF_8))
            af.finishWrite(stream)
        } catch (e: Exception) {
            af.failWrite(stream)
            throw e
        }
    }

    private fun <T> save(name: String, ser: KSerializer<T>, list: List<T>) = synchronized(LOCK) {
        atomicWrite(name, json.encodeToString(ListSerializer(ser), list))
    }

    // ---------- 对话：每个对话一个文件（conversations/<编号>.json） ----------
    // 以前所有对话挤在一个 conversations.json 里，每次保存都要把全部对话读一遍、再写一遍，聊得越多越慢。
    // 现在只写有变化的那个对话；读过的留在内存里，文件没被别人动过就不再读盘。

    private val convDir = File(dir, CONV_DIR)
    private val convCache get() = convCaches.getOrPut(convDir.absolutePath) { HashMap() }

    private fun convFile(id: String) = File(convDir, conversationName(id))

    internal fun invalidateConversations() = synchronized(LOCK) {
        convCaches.remove(convDir.absolutePath)
        pendingRepairs.removeAll { it.parentFile == convDir || it == File(dir, LEGACY_CONVS) }
        Unit
    }

    private fun writeConv(c: Conversation) {
        val f = convFile(c.id)
        convDir.mkdirs()
        atomicWrite("$CONV_DIR/${f.name}", json.encodeToString(Conversation.serializer(), c))
        convCache[f.name] = CachedConv(f.lastModified(), f.length(), c)
    }

    private fun deleteConv(id: String) {
        val f = convFile(id)
        AtomicFile(f).delete()
        File(convDir, f.name + ".prev").delete()
        File(convDir, f.name + ".prev.tmp").delete()
        File(convDir, f.name + ".tmp").delete()
        pendingRepairs.remove(f)
        convCache.remove(f.name)
    }

    /** 读一个对话文件；坏了改名留着，换用副本（和 [loadUnlocked] 一个规矩）。读不出来返回 null。 */
    private fun readConv(f: File): Conversation? {
        val text = try {
            String(AtomicFile(f).readFully(), Charsets.UTF_8)
        } catch (e: java.io.IOException) {
            return null
        }
        return decodeOrRecover("$CONV_DIR/${f.name}", text, Conversation.serializer())
    }

    /**
     * 手机上还有旧的 conversations.json（升级后第一次打开，或者刚从备份恢复）：拆成一个对话一个文件。
     * 先把每个对话都写好，最后才把旧文件改名成 .migrated；中途被杀的话旧文件还在，下次重来一遍。
     * 旧文件留 [MIGRATED_KEEP_DAYS] 天再删，万一拆坏了还能找回。
     */
    private fun migrateLegacyConversations() {
        val legacy = File(dir, LEGACY_CONVS)
        val kept = File(dir, "$LEGACY_CONVS.migrated")
        if (!legacy.exists()) {
            if (kept.exists() && System.currentTimeMillis() - kept.lastModified() > MIGRATED_KEEP_DAYS * 86_400_000L) kept.delete()
            return
        }
        // 只有确实读到 [] 才能清空现有对话；打不开、解析失败都不等于空备份。
        val list = readList(LEGACY_CONVS, Conversation.serializer()) ?: return
        if (legacy in pendingRepairs) return
        // 目录里原有的（上次拆到一半留下的，或者恢复备份前的对话）整个换掉
        convDir.listFiles()?.filter { ".corrupt-" !in it.name }?.forEach { it.delete() }
        convCache.clear()
        list.forEach { writeConv(it) }
        if (legacy.exists()) {
            kept.delete()
            if (legacy.renameTo(kept)) kept.setLastModified(System.currentTimeMillis()) else legacy.delete()
        }
        File(dir, "$LEGACY_CONVS.prev").delete()
    }

    /** 单条读取和全量读取共用同一套缓存、原子恢复、编号校验和旧 Work 兼容规则。只在存储锁内调用。 */
    private fun conversationFile(f: File, cache: HashMap<String, CachedConv>): Conversation? {
        val name = f.name
        val hit = cache[name]?.takeIf { it.modified == f.lastModified() && it.length == f.length() && !File(convDir, "$name.bak").exists() }
        val conv = hit?.conv ?: run {
            cache.remove(name)
            val fresh = readConv(f) ?: return null
            if (convFile(fresh.id).name != name) return null
            if (f !in pendingRepairs) cache[name] = CachedConv(f.lastModified(), f.length(), fresh)
            fresh
        }
        // 拆分模式前开的长任务不能被收窄成 Chat
        return if (!conv.work && conv.goal?.status == "active") conv.copy(work = true) else conv
    }

    /** 已知编号时不用列目录、检查并排序全部对话。特殊编号编码后可能和普通文件名相同，再核对原编号。 */
    internal fun loadConversation(id: String): Conversation? = synchronized(LOCK) {
        migrateLegacyConversations()
        conversationFile(convFile(id), convCache)?.takeIf { it.id == id }
    }

    private fun loadConversationFiles(activeOnly: Boolean = false, requireComplete: Boolean = false): ArrayList<Conversation> {
        migrateLegacyConversations()
        val cache = convCache
        // 写到一半被杀时正式文件可能暂时只剩 .bak / .new，AtomicFile 读的时候会接上，所以这两种也算
        val entries = convDir.list()
        if (requireComplete && (entries == null && convDir.exists() || File(dir, LEGACY_CONVS).exists()))
            throw java.io.IOException("对话目录或旧记录还不能完整读取")
        val names = entries.orEmpty().asSequence().map {
            val name = it.removeSuffix(".bak").removeSuffix(".new")
            if (requireComplete) name.removeSuffix(".prev") else name
        }.filter { it.endsWith(".json") }.toSet()
        val out = if (activeOnly) ArrayList<Conversation>() else ArrayList<Conversation>(names.size)
        for (name in names) {
            val conv = conversationFile(File(convDir, name), cache)
            if (conv == null) {
                if (requireComplete) throw java.io.IOException("部分对话还不能完整读取")
                continue
            }
            if (!activeOnly || conv.goal?.status == "active") out += conv
        }
        cache.keys.retainAll(names)
        return out
    }

    /** 步骤边界只刷这一个对话。与普通保存走同一把锁、同一条串行队列，不覆盖 Worker 的新目标。 */
    internal fun saveReplySnapshot(c: Conversation) = synchronized(LOCK) {
        val old = loadConversation(c.id)
        if (old == null) {
            val f = convFile(c.id)
            if (conversationPending(f)) throw java.io.IOException("无法核对原对话编号，已停止写入")
        }
        val next = if (old != null && old.goalChangedAt > c.goalChangedAt)
            c.copy(goal = old.goal, goalChangedAt = old.goalChangedAt) else c
        if (old != next) writeConv(next)
    }

    /** 全部对话，最近更新的在前。 */
    fun loadConversations(): List<Conversation> = synchronized(LOCK) {
        loadConversationFiles().apply { sortByDescending { it.updatedAt } }
    }

    internal fun conversationsForDeletion(): List<Conversation> = synchronized(LOCK) {
        loadConversationFiles(requireComplete = true)
    }

    /** 进程启动只给还在进行的目标排序，保持原来的调度顺序。 */
    internal fun activeGoalConversations(): List<Conversation> = synchronized(LOCK) {
        loadConversationFiles(activeOnly = true).apply { sortByDescending { it.updatedAt } }
    }

    /**
     * 缺项可能是读取失败或进程里还没同步，不能据此删磁盘文件。只清理用户明确删除的已知对话。
     * 思路来自 deepseek-ai/deepseek-harness packages/goal/goal/，MIT。后台更新的目标不能被前台旧快照盖掉。
     */
    fun saveConversations(list: List<Conversation>, deletedIds: Set<String> = emptySet()) = synchronized(LOCK) {
        migrateLegacyConversations()
        val keep = HashSet<String>()
        for (c in list) {
            if (!keep.add(c.id)) continue
            val f = convFile(c.id)
            val old = conversationFile(f, convCache)
            if (old?.id?.let { it != c.id } == true || old == null && conversationPending(f))
                throw java.io.IOException("无法核对原对话编号，已停止写入")
            val next = if (old != null && old.goalChangedAt > c.goalChangedAt) c.copy(goal = old.goal, goalChangedAt = old.goalChangedAt) else c
            if (old != next) writeConv(next)
        }
        for (id in deletedIds - keep) {
            val f = convFile(id)
            val old = conversationFile(f, convCache)
            if (old?.id == id) deleteConv(id)
            else if (old == null && conversationPending(f))
                throw java.io.IOException("原对话暂不可读，未删除")
        }
    }

    private fun conversationPending(file: File) = file.exists() ||
        File(convDir, "${file.name}.bak").exists() || File(convDir, "${file.name}.new").exists() ||
        File(convDir, "${file.name}.prev").exists()

    /** 只读快照。不能让普通读取时的迁移、修复或忽略坏文件，把有缺口的备份报成成功。 */
    internal fun <T> withArchiveSource(block: (File) -> T): T = synchronized(LOCK) { block(dir) }

    /** 思路来自 deepseek-ai/deepseek-harness packages/goal/goal/，MIT。读改写在同一存储锁内，进展与续做计数一起落盘。 */
    fun changeGoal(id: String, fallback: Conversation?, transform: (Goal?) -> Goal?): Conversation? = synchronized(LOCK) {
        migrateLegacyConversations()
        val f = convFile(id)
        val conv = conversationFile(f, convCache)
            ?: fallback?.takeUnless { conversationPending(f) } ?: return@synchronized null
        if (conv.id != id) return@synchronized null
        val next = conv.copy(goal = transform(conv.goal), goalChangedAt = maxOf(System.currentTimeMillis(), conv.goalChangedAt + 1))
        writeConv(next)
        next
    }
    /** 远程连接的对话（从站点来的）：单独存一份，带着工具调用过程，下一轮接着用；App 里看到的是收件箱合进来的副本。 */
    fun loadRemoteConvs() = load("remote_convs.json", Conversation.serializer())
    private val remoteFenceFile get() = File(app.noBackupFilesDir, "remote-history-fence.json")

    private fun remoteFence(): RemoteHistoryFence = if (remoteFenceFile.exists()) try {
        json.decodeFromString(RemoteHistoryFence.serializer(), SafeFile.readText(remoteFenceFile))
    } catch (e: Exception) {
        throw java.io.IOException("无法核对本机远程清理记录", e)
    } else RemoteHistoryFence()

    private fun remoteReceipt(id: String) = com.jack.ai.tools.TaskCheckpoint.keyOf(id)

    /** 已清理的用户请求只有凭据、没有原文；旧请求即使再次下发也不能重新执行。 */
    internal fun admitRemoteHistory(userId: String): String? = synchronized(LOCK) {
        val fence = remoteFence()
        fence.epoch.takeUnless { remoteReceipt(userId) in fence.erased }
    }

    /** 断开前已开始的操作结束较迟时，防止清理前的实例重新写回远程正文或收件箱。 */
    internal fun writeRemoteHistory(epoch: String, c: Conversation, inbox: InboxItem? = null): Boolean = synchronized(LOCK) {
        if (remoteFence().epoch != epoch) return@synchronized false
        val list = loadRemoteConvs()
        save("remote_convs.json", Conversation.serializer(), if (list.any { it.id == c.id })
            list.map { if (it.id == c.id) c else it } else list + c)
        if (inbox != null) addInbox(inbox)
        true
    }

    /** 只改本机。不向站点发请求、不改外部备份。先保存防重凭据，再移除正文。 */
    internal fun clearRemoteHistory() = synchronized(LOCK) {
        if (loadSettings().remoteOn) throw java.io.IOException("请先关闭远程连接，再清空本机聊天记录")
        val archives = dir.listFiles()?.filter { it.name == "remote_convs.json" || it.name.startsWith("remote_convs.json.") }
            ?: throw java.io.IOException("无法读取本机远程记录")
        val mainNames = setOf("remote_convs.json", "remote_convs.json.bak", "remote_convs.json.prev")
        val old = remoteFence()
        val receipts = old.erased.toMutableSet()
        for (archive in archives.filter { it.name in mainNames }) {
            val rows = try { json.decodeFromString(ListSerializer(Conversation.serializer()), SafeFile.readText(archive)) }
            catch (e: Exception) { throw java.io.IOException("远程记录暂不可核对，未清理", e) }
            for (conversation in rows) for (message in conversation.messages) {
                if (message.role == "user") receipts += remoteReceipt(message.id)
            }
        }
        SafeFile.writeText(remoteFenceFile, json.encodeToString(RemoteHistoryFence.serializer(), RemoteHistoryFence(newId(), receipts)))
        val inbox = loadUnlocked("inbox.json", InboxItem.serializer())
        if (inbox.any { it.remote }) save("inbox.json", InboxItem.serializer(), inbox.filterNot { it.remote })
        // 旧副本里也不能保留已删除的远程正文，其他任务的副本继续保留。
        val previousInbox = File(dir, "inbox.json.prev")
        if (previousInbox.isFile) {
            val previous = try { json.decodeFromString(ListSerializer(InboxItem.serializer()), SafeFile.readText(previousInbox)) }
            catch (e: Exception) { throw java.io.IOException("收件箱旧副本暂不可核对", e) }
            if (previous.any { it.remote }) SafeFile.writeText(previousInbox, json.encodeToString(
                ListSerializer(InboxItem.serializer()), previous.filterNot { it.remote }))
        }
        archives.forEach { java.nio.file.Files.deleteIfExists(it.toPath()) }
        val outbox = File(app.noBackupFilesDir, "remote-replies")
        if (outbox.exists() && !outbox.deleteRecursively()) throw java.io.IOException("未能清理本机远程待发回执")
        Unit
    }
    fun loadProjects() = load("projects.json", Project.serializer())
    fun saveProjects(list: List<Project>) = save("projects.json", Project.serializer(), list)

    fun loadMemories() = load("memories.json", MemoryItem.serializer())
    fun saveMemories(list: List<MemoryItem>) = save("memories.json", MemoryItem.serializer(), list)
    /**
     * 在最新的记忆上改并存下，读、改、写在同一把锁里：几个对话同时回看、做梦、Kavi 存记忆、用户手改，
     * 谁也不会拿旧快照把别人刚存的盖掉。transform 返回 null 表示不改。返回存下的（或没改时现在的）列表。
     * transform 里不要做联网这类慢事，算好要改什么再进来。
     */
    fun updateMemories(transform: (List<MemoryItem>) -> List<MemoryItem>?): List<MemoryItem> = synchronized(LOCK) {
        val live = loadMemories()
        val next = transform(live) ?: return live
        saveMemories(next)
        next
    }
    fun loadDreams() = load("dreams.json", DreamEntry.serializer())
    fun saveDreams(list: List<DreamEntry>) = save("dreams.json", DreamEntry.serializer(), list)

    fun loadLibrary() = load("library.json", LibraryDoc.serializer())
    fun saveLibrary(list: List<LibraryDoc>) = save("library.json", LibraryDoc.serializer(), list)
    fun libraryText(id: String): String = runCatching { SafeFile.readText(File(File(dir, "library"), "$id.txt")) }.getOrDefault("")
    fun saveLibraryText(id: String, text: String) {
        File(dir, "library").mkdirs()
        SafeFile.writeText(File(File(dir, "library"), "$id.txt"), text)
    }
    fun deleteLibraryText(id: String) { File(File(dir, "library"), "$id.txt").delete() }
    fun loadKbs() = load("knowledge_bases.json", KnowledgeBase.serializer())
    fun saveKbs(list: List<KnowledgeBase>) = save("knowledge_bases.json", KnowledgeBase.serializer(), list)

    fun loadCards() = load("flashcards.json", Flashcard.serializer())
    fun saveCards(list: List<Flashcard>) = save("flashcards.json", Flashcard.serializer(), list)

    fun loadSiteNotes() = load("browser_site_notes.json", SiteNote.serializer())
    fun saveSiteNotes(list: List<SiteNote>) = save("browser_site_notes.json", SiteNote.serializer(), list)
    fun loadHistory() = load("browser_history.json", HistoryEntry.serializer())
    fun saveHistory(list: List<HistoryEntry>) = save("browser_history.json", HistoryEntry.serializer(), list)
    fun loadPrices() = load("price_log.json", PricePoint.serializer())
    fun savePrices(list: List<PricePoint>) = save("price_log.json", PricePoint.serializer(), list)
    fun loadNudges() = load("nudges.json", Nudge.serializer())
    fun saveNudges(list: List<Nudge>) = save("nudges.json", Nudge.serializer(), list.takeLast(200))
    fun addNudge(n: Nudge) = synchronized(LOCK) { saveNudges(loadUnlocked("nudges.json", Nudge.serializer()) + n) }
    fun loadDownloads() = load("downloads.json", DownloadRecord.serializer())
    fun saveDownloads(list: List<DownloadRecord>) = save("downloads.json", DownloadRecord.serializer(), list.takeLast(500))
    /** 记下载过的文件（最多留 500 条）。 */
    fun addDownloads(items: List<DownloadRecord>) = synchronized(LOCK) { saveDownloads(loadDownloads() + items) }
    fun loadFlows() = load("browser_flows.json", BrowserFlow.serializer())
    fun saveFlows(list: List<BrowserFlow>) = save("browser_flows.json", BrowserFlow.serializer(), list)

    fun loadRoutines() = load("routines.json", Routine.serializer())
    fun saveRoutines(list: List<Routine>) = save("routines.json", Routine.serializer(), list)

    fun addInbox(item: InboxItem) = synchronized(LOCK) {
        val current = loadUnlocked("inbox.json", InboxItem.serializer())
        if (current.any { it.convId == item.convId && it.answerId == item.answerId }) return@synchronized
        val list = current + item
        atomicWrite("inbox.json", json.encodeToString(ListSerializer(InboxItem.serializer()), list))
        Unit
    }

    /** 合并落盘成功后才清空。在同一把锁里完成，避免把刚到的下一批一起删掉。 */
    fun takeInbox(accept: (InboxItem) -> Boolean = { true },
                  beforeClear: (List<InboxItem>) -> Unit = {}): List<InboxItem> = synchronized(LOCK) {
        val (ready, held) = loadUnlocked("inbox.json", InboxItem.serializer()).partition(accept)
        if (ready.isNotEmpty()) {
            beforeClear(ready)
            if (held.isEmpty()) AtomicFile(File(dir, "inbox.json")).delete()
            else save("inbox.json", InboxItem.serializer(), held)
        }
        ready
    }

    /** 攒着等 Kavi 看的微信消息。去重也要检查已经领取、还没有完成的批次。 */
    fun addWeChat(m: WeChatMsg): Boolean = synchronized(LOCK) {
        val list = loadUnlocked(WECHAT_PENDING, WeChatMsg.serializer())
        // 损坏的旧回执会阻止执行，但不应因此吞掉后续收到的新通知。
        val active = runCatching { readWeChat() }.getOrNull()
        fun same(it: WeChatMsg) = it.from == m.from && it.text == m.text && m.at - it.at < 10 * 60_000L
        if (list.any(::same) || active?.messages?.any(::same) == true) return false
        // 太久没处理（比如一直没网）也不无限攒：留最新的 300 条，独立保留已领取批次。
        save(WECHAT_PENDING, WeChatMsg.serializer(), (list + m).takeLast(300))
        true
    }

    private fun readWeChat(): WeChatBatch? {
        val f = File(dir, WECHAT_ACTIVE)
        if (!f.exists()) return null
        return try {
            json.decodeFromString(WeChatBatch.serializer(), SafeFile.readText(f)).also {
                if (it.id.isBlank() || it.messages.isEmpty()) throw java.io.IOException("微信批次记录不完整")
            }
        } catch (e: Exception) {
            throw java.io.IOException("无法核对微信批次，未发起新执行", e)
        }
    }

    internal fun claimWeChat(): WeChatBatch? = synchronized(LOCK) {
        val pending = loadUnlocked(WECHAT_PENDING, WeChatMsg.serializer())
        val previous = readWeChat()
        val batch = previous ?: if (pending.isEmpty()) return@synchronized null else {
            WeChatBatch(newId(), System.currentTimeMillis(), pending).also {
                SafeFile.writeText(File(dir, WECHAT_ACTIVE), json.encodeToString(WeChatBatch.serializer(), it))
            }
        }
        // 两步之间被杀也没关系：已领取的批次仍是唯一权威，只去掉尚未挪完的相同消息。
        val claimed = batch.messages.toHashSet()
        if (pending.any { it in claimed }) save(WECHAT_PENDING, WeChatMsg.serializer(), pending.filterNot { it in claimed })
        batch
    }

    internal fun finishWeChat(id: String) = synchronized(LOCK) {
        if (readWeChat()?.id == id) java.nio.file.Files.deleteIfExists(File(dir, WECHAT_ACTIVE).toPath())
        Unit
    }

    fun loadUsage() = load("usage.json", UsageDay.serializer())

    fun loadToolStats() = load("tool_stats.json", ToolStat.serializer())

    /** 发过信的地址（小写）。读过外部内容后发给不在这里的地址，完全授权下也要确认。 */
    fun knownRecipients(): Set<String> = load("recipients.json", String.serializer()).toSet()

    fun addRecipients(list: Collection<String>) = synchronized(LOCK) {
        val all = (loadUnlocked("recipients.json", String.serializer()) + list.map { it.lowercase() }).distinct()
        atomicWrite("recipients.json", json.encodeToString(ListSerializer(String.serializer()), all.takeLast(2000)))
    }

    fun loadFeedback() = load("feedback.json", Feedback.serializer())

    fun addFeedback(f: Feedback) = synchronized(LOCK) {
        val list = loadUnlocked("feedback.json", Feedback.serializer()) + f
        atomicWrite("feedback.json", json.encodeToString(ListSerializer(Feedback.serializer()), list.takeLast(100)))
    }

    fun clearFeedback() = synchronized(LOCK) { AtomicFile(File(dir, "feedback.json")).delete(); Unit }

    /** 记一次工具调用。 */
    fun loadToolErrors() = load("tool_errors.json", ToolError.serializer())
    /** 记下没做成的工具调用（只留最近 30 条）。 */
    fun addToolError(e: ToolError) = synchronized(LOCK) {
        atomicWrite("tool_errors.json", json.encodeToString(ListSerializer(ToolError.serializer()), (loadUnlocked("tool_errors.json", ToolError.serializer()) + e).takeLast(30)))
    }

    fun addToolStat(name: String, failed: Boolean) = synchronized(LOCK) {
        val list = loadUnlocked("tool_stats.json", ToolStat.serializer()).toMutableList()
        val i = list.indexOfFirst { it.name == name }
        val old = if (i >= 0) list[i] else ToolStat(name)
        val new = old.copy(calls = old.calls + 1, failures = old.failures + if (failed) 1 else 0)
        if (i >= 0) list[i] = new else list += new
        atomicWrite("tool_stats.json", json.encodeToString(ListSerializer(ToolStat.serializer()), list))
    }

    /**
     * 记一笔用量（按天、按模型累加），并按请求发生的这一刻的价格算钱。
     * cacheHit 为 null 表示服务没返回缓存命中数。返回这次花了多少元，不知道价格时返回 null。
     */
    /** 后台调模型的用量回调：记账时写明是干什么的（统计页「后台 · 聊天时回看」），不再只写「后台」。 */
    fun usage(label: String): (Endpoint, Int, Int?, Int) -> Unit = { e, p, h, c -> addUsage(e, p, h, c, label = "后台 · $label") }

    fun addUsage(ep: Endpoint, prompt: Int, cacheHit: Int?, completion: Int, label: String = "", prefix: String = "", exact: Double? = null, sessionKey: String? = null): Double? = synchronized(LOCK) {
        val now = System.currentTimeMillis()
        val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(now))
        val price = Pricing.priceAt(ep, now)
        val reportedHit = cacheHit.knownCacheHit(prompt)
        val hit = reportedHit ?: 0
        // 服务直接给了这次的花费（OpenRouter）就用它：本地单价是拉模型列表时的快照，也不含缓存写入的溢价
        val cost = exact ?: price?.let { Pricing.cost(it, prompt, hit, completion) }
        // 套餐、代理和手填单价都按原规则记账。标准 API 折算只作对比，不参与预算。
        val reference = if (ep.deepseek) null else GptApiPrice.usd(ep.model, prompt, hit, completion)
        val list = loadUnlocked("usage.json", UsageDay.serializer()).toMutableList()
        val i = list.indexOfFirst { it.date == date && it.model == ep.key }
        val old = if (i >= 0) list[i] else UsageDay(date, ep.key, costed = true)
        // 旧版本记的这一天先换算成当场计价的格式，再往上加
        val base = if (old.costed) old else old.copy(cost = old.costYuan() ?: 0.0, costed = true, hitKnown = old.cacheHit > 0)
        val new = base.copy(
            prompt = base.prompt + prompt, cacheHit = base.cacheHit + hit,
            completion = base.completion + completion, requests = base.requests + 1,
            cost = base.cost + (cost ?: 0.0),
            unpriced = base.unpriced + if (cost == null) 1 else 0,
            hitKnown = base.hitKnown || reportedHit != null,
            cacheSample = base.cacheSample.add(prompt, reportedHit),
            apiReferenceUsd = base.apiReferenceUsd + (reference ?: 0.0),
            apiReferenceRequests = base.apiReferenceRequests + if (reference != null) 1 else 0,
        )
        if (i >= 0) list[i] = new else list += new
        atomicWrite("usage.json", json.encodeToString(ListSerializer(UsageDay.serializer()), list.takeLast(800)))
        // 最近每一次请求单独记一笔（用量页看缓存命中）
        val recent = loadUnlocked("usage_recent.json", UsageRecord.serializer())
        val session = sessionKey?.takeIf { it.isNotBlank() }?.let {
            java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8))
                .take(12).joinToString("") { b -> "%02x".format(b) }
        }
        atomicWrite("usage_recent.json", json.encodeToString(ListSerializer(UsageRecord.serializer()),
            (recent + UsageRecord(now, ep.key, label, prompt, reportedHit, completion, cost, prefix, session, reported = true, apiReferenceUsd = reference)).takeLast(RECENT_REQUESTS)))
        checkBudget(list, date.take(7))
        Quota.add(app, (prompt + completion).toLong(), now)
        cost
    }

    fun recentRequests(): List<UsageRecord> = synchronized(LOCK) { loadUnlocked("usage_recent.json", UsageRecord.serializer()) }

    /** 记一次按次收费的调用（比如 DeepSeek 联网），算进当天统计。 */
    fun addPaidCall(key: String, price: Double) = synchronized(LOCK) {
        val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val list = loadUnlocked("usage.json", UsageDay.serializer()).toMutableList()
        val i = list.indexOfFirst { it.date == date && it.model == key }
        val old = if (i >= 0) list[i] else UsageDay(date, key, costed = true)
        val new = old.copy(requests = old.requests + 1, cost = old.cost + price, costed = true)
        if (i >= 0) list[i] = new else list += new
        atomicWrite("usage.json", json.encodeToString(ListSerializer(UsageDay.serializer()), list.takeLast(800)))
        checkBudget(list, date.take(7))
    }

    /** 本月花费到预算的 80% 和 100% 时各提醒一次。 */
    private fun checkBudget(list: List<UsageDay>, month: String) {
        val budget = prefs.getFloat("monthlyBudget", 0f).toDouble()
        if (budget <= 0) return
        val spent = list.filter { it.date.startsWith(month) }.sumOf { it.costYuan() ?: 0.0 }
        val level = when {
            spent >= budget -> 100
            spent >= budget * 0.8 -> 80
            else -> return
        }
        val sent = prefs.getString("budgetAlert", "") ?: ""
        val key = "$month:$level"
        if (sent == key || (level == 80 && sent == "$month:100")) return
        prefs.edit().putString("budgetAlert", key).apply()
        val text = String.format(java.util.Locale.US, "本月已花 ¥%.2f，预算 ¥%.2f", spent, budget)
        Routines.notify(app, "budget", if (level == 100) "本月预算已用完" else "本月预算已用 80%", text)
    }

    /** 备份用：导出全部设置（不含两个 Key）。 */
    fun exportPrefs(): String {
        val obj = kotlinx.serialization.json.buildJsonObject {
            prefs.all.forEach { (k, raw) ->
                // 加密存的先解开再按原来的规矩去掉 Key（备份要能在别的手机上读）
                val opened = if (raw is String) Secrets.open(raw) else raw
                // 代理的订阅地址和节点里有密码，也不进备份
                if (k == "apiKey" || k == "tavilyKey" || k == "exaKey" || k == "proxySub" || k == "proxyNodes" || k == "notionToken" || k == "githubToken" || k == "remoteKey") return@forEach
                // 工具包的代码不在备份里（备份只有设置），带过去也用不了；它们的 Key 也不该进备份
                if (k == "packs") return@forEach
                // 其他服务的 Key 也不进备份
                val v = if (k == "providers" && opened is String) runCatching {
                    val list = json.decodeFromString(ListSerializer(Provider.serializer()), opened).map { it.copy(apiKey = "") }
                    json.encodeToString(ListSerializer(Provider.serializer()), list)
                }.getOrDefault("[]")
                // 邮箱授权码也不进备份
                else if (k == "mail" && opened is String) runCatching {
                    json.encodeToString(MailAccount.serializer(), json.decodeFromString(MailAccount.serializer(), opened).copy(password = ""))
                }.getOrDefault("")
                // 连接器的 Key 也不进备份
                else if (k == "mcpServers" && opened is String) runCatching {
                    val list = json.decodeFromString(ListSerializer(McpServer.serializer()), opened).map { it.copy(key = "", oauth = "") }
                    json.encodeToString(ListSerializer(McpServer.serializer()), list)
                }.getOrDefault("[]")
                else if (k == "mails" && opened is String) runCatching {
                    val list = json.decodeFromString(ListSerializer(MailAccount.serializer()), opened).map { it.copy(password = "") }
                    json.encodeToString(ListSerializer(MailAccount.serializer()), list)
                }.getOrDefault("[]") else opened
                val e = when (v) {
                    is Boolean -> kotlinx.serialization.json.JsonPrimitive(v)
                    is Number -> kotlinx.serialization.json.JsonPrimitive(v)
                    is String -> kotlinx.serialization.json.JsonPrimitive(v)
                    is Set<*> -> kotlinx.serialization.json.JsonArray(v.map { kotlinx.serialization.json.JsonPrimitive(it.toString()) })
                    else -> return@forEach
                }
                val t = when (v) { is Boolean -> "b"; is Int -> "i"; is Long -> "l"; is Float -> "f"; is String -> "s"; else -> "set" }
                put(k, kotlinx.serialization.json.buildJsonObject { put("t", kotlinx.serialization.json.JsonPrimitive(t)); put("v", e) })
            }
        }
        return obj.toString()
    }

    // 只有已知类型的用户偏好才能恢复。本机授权、采集和远程开关从不从备份赋值。
    private val restorablePrefs by lazy {
        val groups = mapOf(
        "b" to """
            webSearch2 thinkSummary summaryCollapsed memoryEnabled chatReview bizStarts
            linuxSandbox dsVoice tourAsked bubbleAccent richMotion updateWifiOnly linksInApp
            localPrefer localLlm floatBall
        """.trim().split(Regex("\\s+")).toSet(),
        "s" to """
            model thinking themeMode presets memorySpaces workTemplates chatModel chatThinking
            workModel workThinking userName aboutMe replyStyle customSkills fontChoice dsVoiceId
            voiceInput tabBar pinnedPages drawerOrder accent providers fallbackModels backgroundModel
            subagentModel mails mcpServers appIcon localModel phonePace
            mail
        """.trim().split(Regex("\\s+")).toSet(),
        "f" to """
            temperature workCostLimit5 fontScale monthlyBudget
        """.trim().split(Regex("\\s+")).toSet(),
        "l" to """
            quotaFiveHours quotaWeek
        """.trim().split(Regex("\\s+")).toSet(),
        "i" to """
            compressTokens2 quietStart quietEnd
        """.trim().split(Regex("\\s+")).toSet(),
        "set" to """
            disabledSkills
        """.trim().split(Regex("\\s+")).toSet(),
        )
        groups.flatMap { (type, names) -> names.map { it to type } }.toMap()
    }

    internal fun preparePrefsImport(text: String): () -> Unit {
        val obj = Json.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject
            ?: throw IllegalArgumentException("备份的设置格式不对")
        val values = obj.mapNotNull { (k, element) ->
            val type = restorablePrefs[k] ?: return@mapNotNull null
            // 旧版有时用空字符串代替没有可导出的旧邮箱。
            if (k == "mail" && "mails" in obj) return@mapNotNull null
            val item = element as? kotlinx.serialization.json.JsonObject
            val v = item?.get("v")
            val p = v as? kotlinx.serialization.json.JsonPrimitive
            val declared = (item?.get("t") as? kotlinx.serialization.json.JsonPrimitive)?.content
            // 不让错误类型破坏后续启动；已知类型变迁的旧偏好保留本机原值。
            if (declared != type) return@mapNotNull null
            val value: Any? = when (type) {
                "b" -> p?.content?.toBooleanStrictOrNull()
                "i" -> p?.content?.toIntOrNull()
                "l" -> p?.content?.toLongOrNull()
                "f" -> p?.content?.toFloatOrNull()?.takeIf { it.isFinite() }
                "s" -> p?.takeIf { it.isString }?.content
                "set" -> (v as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { x -> x.isString }?.content
                }?.toSet()
                else -> null
            }
            value?.let { k to it }
        }.toMap()
        val providerSer = ListSerializer(Provider.serializer())
        val mailSer = ListSerializer(MailAccount.serializer())
        val mcpSer = ListSerializer(McpServer.serializer())
        val providers = (values["providers"] as? String)?.let { json.decodeFromString(providerSer, it) }
        val mails = (values["mails"] as? String)?.let { json.decodeFromString(mailSer, it) }
            ?: (values["mail"] as? String)?.takeIf { it.isNotBlank() }?.let { listOf(json.decodeFromString(MailAccount.serializer(), it)) }
        val mcp = (values["mcpServers"] as? String)?.let { json.decodeFromString(mcpSer, it) }
        return {
            synchronized(SETTINGS_LOCK) {
                val old = loadSettings()
                val ed = prefs.edit()
                for ((k, v) in values) {
                    if (k in setOf("providers", "mail", "mails", "mcpServers")) continue
                    when (v) {
                        is Boolean -> ed.putBoolean(k, v)
                        is Int -> ed.putInt(k, v)
                        is Long -> {
                            val local = (prefs.all[k] as? Long) ?: 0L
                            ed.putLong(k, if (k in setOf("quotaFiveHours", "quotaWeek") && local > 0)
                                if (v > 0) minOf(local, v) else local else v)
                        }
                        is Float -> {
                            val local = (prefs.all[k] as? Float) ?: 0f
                            ed.putFloat(k, if (k in setOf("workCostLimit5", "monthlyBudget") && local > 0)
                                if (v > 0) minOf(local, v) else local else v)
                        }
                        is String -> ed.putString(k, v)
                        is Set<*> -> ed.putStringSet(k, v.filterIsInstance<String>().toSet())
                    }
                }
                // 仅相同账号、地址和路线重用本机凭据；备份自带的密码、令牌一律不接收。
                providers?.let { list -> ed.putString("providers", Secrets.seal(json.encodeToString(providerSer, list.map { p ->
                    val own = old.providers.firstOrNull { it.id == p.id && it.baseUrl == p.baseUrl && it.workspaceId == p.workspaceId }
                    p.copy(apiKey = own?.apiKey.orEmpty())
                }))) }
                mails?.let { list -> ed.putString("mails", Secrets.seal(json.encodeToString(mailSer, list.map { m ->
                    val own = old.mails.firstOrNull { it.copy(password = "") == m.copy(password = "") }
                    m.copy(password = own?.password.orEmpty())
                }))).remove("mail") }
                mcp?.let { list -> ed.putString("mcpServers", Secrets.seal(json.encodeToString(mcpSer, list.map { m ->
                    val own = old.mcpServers.firstOrNull { it.id == m.id && it.url == m.url && it.route == m.route }
                    m.copy(key = own?.key.orEmpty(), oauth = own?.oauth.orEmpty(),
                        enabled = own?.enabled == true && m.enabled, askFirst = own?.askFirst != false || m.askFirst)
                }))) }
                if (!ed.commit()) throw java.io.IOException("本机设置未能写入")
            }
        }
    }

    fun importPrefs(text: String) = preparePrefsImport(text).invoke()

    var lastDreamAt: Long
        get() = prefs.getLong("lastDreamAt", 0L)
        set(v) { prefs.edit().putLong("lastDreamAt", v).apply() }

    /** 加密存的那几项（Key、令牌、授权码、代理）：读出来先解开，见 [Secrets]。 */
    private fun secret(k: String, def: String?): String? = prefs.getString(k, def)?.let(Secrets::open)

    /** 读设置；正式版把它没有的功能一律当成关着（从开发版的备份恢复过来也一样）。 */
    fun loadSettings(): Settings = com.jack.ai.Edition.limit(loadSettingsRaw())

    /** 只有远程开关和断开动作需要同步落盘；不用等整份设置的异步写入。 */
    internal fun commitRemoteOn(on: Boolean): Boolean = synchronized(SETTINGS_LOCK) {
        val saved = prefs.edit().putBoolean("remoteOn", on).commit()
        settingsChanged.tryEmit(loadSettings())
        saved && prefs.getBoolean("remoteOn", !on) == on
    }

    /** 远程取件返回时只复核连接，避免再把所有模型、预设和技能解码一遍。 */
    internal fun stillConnected(s: Settings) = prefs.getBoolean("remoteOn", false) &&
        prefs.getString("remoteUrl", "") == s.remoteUrl && secret("remoteKey", "") == s.remoteKey

    private fun loadSettingsRaw(): Settings {
        val presets = prefs.getString("presets", null)?.let {
            runCatching { json.decodeFromString(ListSerializer(Preset.serializer()), it) }.getOrNull()
        } ?: DEFAULT_PRESETS
        // 旧版用的 deepseek-chat / deepseek-reasoner 已经下线，自动换成新模型
        val oldModel = prefs.getString("model", MODEL_FLASH) ?: MODEL_FLASH
        // Pro 还没发布、官方转给 Flash，却按 Pro 价记账：以前默认选的 Pro 一次性换成 Flash（之后用户再选 Pro 不动它）
        // 换完马上写回去：只记「换过了」不写新值的话，下次启动又读回 Pro（以前就是这样，所以换了个键再换一次）
        val proToFlash = !prefs.getBoolean("proToFlash2", false)
        if (proToFlash) prefs.edit().putBoolean("proToFlash2", true).apply {
            if (oldModel == MODEL_PRO) putString("model", MODEL_FLASH)
            if (prefs.getString("workModel", null) == MODEL_PRO) putString("workModel", MODEL_FLASH)
            if (prefs.getString("chatModel", null) == MODEL_PRO) putString("chatModel", MODEL_FLASH)
        }.apply()
        val model = when (oldModel) {
            "deepseek-chat", "deepseek-reasoner", "deepseek-v4-flash" -> MODEL_FLASH
            MODEL_PRO -> if (proToFlash) MODEL_FLASH else oldModel
            else -> oldModel
        }
        val thinking = ThinkLevel.parse(prefs.getString("thinking", null))
            ?: if (oldModel == "deepseek-chat") ThinkLevel.OFF else ThinkLevel.HIGH
        // Chat 和 Work 合并成一套模型：上次停在 Work 时，当前的是 Work 的那套，换回 Chat 的（下次存设置时 activeWork 就写成 false）
        val wasWork = prefs.getBoolean("activeWork", false)
        val chatModel = (prefs.getString("chatModel", "") ?: "").let { if (proToFlash && it == MODEL_PRO) MODEL_FLASH else it }
        val chatThinking = ThinkLevel.parse(prefs.getString("chatThinking", null))
        return Settings(
            apiKey = secret("apiKey", "") ?: "",
            tavilyKey = secret("tavilyKey", "") ?: "",
            exaKey = secret("exaKey", "") ?: "",
            webSearch = prefs.getBoolean("webSearch2", true),
            baseUrl = prefs.getString("baseUrl", DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL,
            model = if (wasWork && chatModel.isNotBlank()) chatModel else model,
            thinking = if (wasWork) chatThinking ?: thinking else thinking,
            // 温度和压缩门槛不再给调（滑条容易误碰，压缩被拖到 50k 都没发现）：固定用默认值，以前存的不读
            temperature = 1.0f,
            themeMode = runCatching { ThemeMode.valueOf(prefs.getString("themeMode", "SYSTEM")!!) }
                .getOrDefault(ThemeMode.SYSTEM),
            presets = presets,
            memorySpaces = prefs.getString("memorySpaces", null)?.let {
                runCatching { json.decodeFromString(ListSerializer(MemorySpace.serializer()), it) }.getOrNull()
            }.orEmpty(),
            workTemplates = (prefs.getString("workTemplates", null)?.let {
                runCatching { json.decodeFromString(ListSerializer(Preset.serializer()), it) }.getOrNull()
            } ?: DEFAULT_WORK_TEMPLATES).let { list ->
                // 自检模板总是用最新版（工具变了它也要跟着变）；用户删掉过也补回来
                list.filterNot { it.id == SELF_CHECK.id } + SELF_CHECK
            },
            activeWork = false,
            chatModel = chatModel,
            chatThinking = chatThinking,
            workModel = (prefs.getString("workModel", MODEL_FLASH) ?: MODEL_FLASH).let { if (proToFlash && it == MODEL_PRO) MODEL_FLASH else it },
            workThinking = ThinkLevel.parse(prefs.getString("workThinking", null)) ?: ThinkLevel.HIGH,
            // 默认值从 1 元改成了 5 元，换个键名，旧的默认值不沿用
            workCostLimit = prefs.getFloat("workCostLimit5", 5f).toDouble(),
            quotaFiveHours = prefs.getLong("quotaFiveHours", 2_000_000),
            quotaWeek = prefs.getLong("quotaWeek", 20_000_000),
            thinkSummary = prefs.getBoolean("thinkSummary", true),
            summaryCollapsed = prefs.getBoolean("summaryCollapsed", false),
            // 压缩门槛：200k 到 1M（换了个键，以前误拖到 50k 存下的旧值不再读）
            compressTokens = prefs.getInt("compressTokens2", COMPRESS_MIN).coerceIn(COMPRESS_MIN, COMPRESS_MAX),
            memoryEnabled = prefs.getBoolean("memoryEnabled", true),
            dreamEnabled = prefs.getBoolean("dreamEnabled", true),
            chatReview = prefs.getBoolean("chatReview", true),
            proactive = prefs.getBoolean("proactive", true),
            userName = prefs.getString("userName", "") ?: "",
            aboutMe = prefs.getString("aboutMe", "") ?: "",
            replyStyle = prefs.getString("replyStyle", "") ?: "",
            disabledSkills = prefs.getStringSet("disabledSkills", emptySet())?.toSet() ?: emptySet(),
            customSkills = prefs.getString("customSkills", null)?.let {
                runCatching { json.decodeFromString(ListSerializer(Skill.serializer()), it) }.getOrNull()
            } ?: emptyList(),
            fontScale = prefs.getFloat("fontScale", 1f),
            fontChoice = prefs.getString("fontChoice", "") ?: "",
            // 以前这几个只改在内存里、没存：App 一重开就回到默认
            bizStarts = prefs.getBoolean("bizStarts", true),
            linuxSandbox = prefs.getBoolean("linuxSandbox", false),
            quietStart = prefs.getInt("quietStart", -1),
            quietEnd = prefs.getInt("quietEnd", 8),
            dsVoice = prefs.getBoolean("dsVoice", false),
            dsVoiceId = prefs.getString("dsVoiceId", "stella") ?: "stella",
            tourAsked = prefs.getBoolean("tourAsked", false),
            voiceInput = prefs.getString("voiceInput", "kavi") ?: "kavi",
            // 底栏：没存过是 null（用默认那几个）；存过空列表就是只留「聊天」
            tabBar = prefs.getString("tabBar", null)?.let { raw ->
                runCatching { json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrNull()
            },
            drawerOrder = prefs.getString("drawerOrder", null)?.let { raw ->
                runCatching { json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrNull()
            }.orEmpty(),
            pinnedPages = prefs.getString("pinnedPages", null)?.let { raw ->
                runCatching { json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrNull()
            }.orEmpty(),
            // 换成纯黑白风格时，以前的强调色一次性换成「黑白」（之后用户再选别的不动它）
            accent = if (!prefs.getBoolean("monoTheme", false)) { prefs.edit().putBoolean("monoTheme", true).putString("accent", "mono").apply(); "mono" }
                else prefs.getString("accent", "mono") ?: "mono",
            bubbleAccent = prefs.getBoolean("bubbleAccent", true),
            richMotion = prefs.getBoolean("richMotion", true),
            appLock = prefs.getBoolean("appLock", false),
            monthlyBudget = prefs.getFloat("monthlyBudget", 0f).toDouble(),
            fullAuthUntil = prefs.getLong("fullAuthUntil", 0L),
            mails = secret("mails", null)?.let { runCatching { json.decodeFromString(ListSerializer(MailAccount.serializer()), it) }.getOrNull() }
                // 旧版本只有一个邮箱
                ?: listOfNotNull(secret("mail", null)?.let { runCatching { json.decodeFromString(MailAccount.serializer(), it) }.getOrNull() }),
            providers = secret("providers", null)?.let {
                runCatching { json.decodeFromString(ListSerializer(Provider.serializer()), it) }.getOrNull()
            } ?: emptyList(),
            alwaysAllow = prefs.getString("alwaysAllow", null)?.let { runCatching { json.decodeFromString(ListSerializer(AllowRule.serializer()), it) }.getOrNull() }.orEmpty(),
            mcpServers = secret("mcpServers", null)?.let {
                runCatching { json.decodeFromString(ListSerializer(McpServer.serializer()), it) }.getOrNull()
            } ?: emptyList(),
            packs = secret("packs", null)?.let {
                runCatching { json.decodeFromString(ListSerializer(com.jack.ai.data.packs.InstalledPack.serializer()), it) }.getOrNull()
            } ?: emptyList(),
            proxyEnabled = prefs.getBoolean("proxyEnabled", false),
            proxySub = secret("proxySub", "") ?: "",
            proxyNodes = secret("proxyNodes", null)?.let {
                runCatching { json.decodeFromString(ListSerializer(ProxyNode.serializer()), it) }.getOrNull()
            } ?: emptyList(),
            proxyNode = prefs.getString("proxyNode", "") ?: "",
            proxyOpenAi = prefs.getString("proxyOpenAi", "") ?: "",
            proxyEntry = prefs.getString("proxyEntry", "") ?: "",
            proxyApps = prefs.getString("proxyApps", null)?.let { runCatching { json.decodeFromString(ListSerializer(String.serializer()), it) }.getOrNull() }.orEmpty(),
            proxyAppsOn = prefs.getBoolean("proxyAppsOn", false),
            proxyHardened = prefs.getBoolean("proxyHardened", true),
            appIcon = prefs.getString("appIcon", "k") ?: "k",
            notionToken = secret("notionToken", "") ?: "",
            githubToken = secret("githubToken", "") ?: "",
            autoUpdate = prefs.getBoolean("autoUpdate", true),
            updateWifiOnly = prefs.getBoolean("updateWifiOnly", false),
            wechatWatch = prefs.getBoolean("wechatWatch", false),
            wechatSkip = prefs.getString("wechatSkip", "") ?: "",
            linksInApp = prefs.getBoolean("linksInApp", true),
            phoneFolders = prefs.getString("phoneFolders", null)?.let {
                runCatching { json.decodeFromString(ListSerializer(PhoneFolder.serializer()), it) }.getOrNull()
            }.orEmpty(),
            localModel = prefs.getString("localModel", "") ?: "",
            localPrefer = prefs.getBoolean("localPrefer", false),
            localLlm = prefs.getBoolean("localLlm", false),
            floatBall = prefs.getBoolean("floatBall", false),
            phoneBackground = prefs.getBoolean("phoneBackground", false),
            phonePace = com.wangzan101.mika.core.cap.phone.OperatingPace.parse(prefs.getString("phonePace", null)),
            noticeWatch = prefs.getBoolean("noticeWatch", false),
            noticeSkip = prefs.getString("noticeSkip", null)?.let { runCatching { json.decodeFromString(ListSerializer(String.serializer()), it) }.getOrNull() }.orEmpty(),
            contactsOn = prefs.getBoolean("contactsOn", false),
            locationOn = prefs.getBoolean("locationOn", false),
            usageOn = prefs.getBoolean("usageOn", false),
            remoteOn = prefs.getBoolean("remoteOn", false),
            remoteUrl = prefs.getString("remoteUrl", "") ?: "",
            remoteKey = secret("remoteKey", "") ?: "",
            remotePhone = prefs.getBoolean("remotePhone", false),
            phoneApps = prefs.getString("phoneApps", null)?.let { runCatching { json.decodeFromString(ListSerializer(String.serializer()), it) }.getOrNull() }.orEmpty(),
            fallbackModels = prefs.getString("fallbackModels", null)?.let { runCatching { json.decodeFromString(ListSerializer(String.serializer()), it) }.getOrNull() }.orEmpty(),
            backgroundModel = prefs.getString("backgroundModel", "") ?: "",
            subagentModel = prefs.getString("subagentModel", "") ?: "",
        ).also { com.jack.ai.api.Net.apply(it) }
    }

    /**
     * 在最新存着的设置上改一处再存，返回存下的那份。界面和后台都走这里：谁都不拿自己手里的旧设置整份写回去
     * （以前连接器在后台续了令牌，界面一改别的设置，又把旧令牌写回去了）。
     */
    fun updateSettings(transform: (Settings) -> Settings): Settings = synchronized(SETTINGS_LOCK) {
        transform(loadSettings()).also { saveSettings(it) }
    }

    fun saveSettings(s: Settings) = synchronized(SETTINGS_LOCK) {
        prefs.edit()
            .putString("apiKey", Secrets.seal(s.apiKey))
            .putString("tavilyKey", Secrets.seal(s.tavilyKey))
            .putString("exaKey", Secrets.seal(s.exaKey))
            .putBoolean("webSearch2", s.webSearch)
            .putString("baseUrl", s.baseUrl)
            .putString("model", s.model)
            .putString("thinking", s.thinking.name)
            .putFloat("temperature", s.temperature)
            .putString("themeMode", s.themeMode.name)
            .putString("presets", json.encodeToString(ListSerializer(Preset.serializer()), s.presets))
            .putString("memorySpaces", json.encodeToString(ListSerializer(MemorySpace.serializer()), s.memorySpaces))
            // 底层提示词固定用内置的，旧版本存过的清掉
            .remove("devPrompt2")
            .remove("workDevPrompt")
            .putString("workTemplates", json.encodeToString(ListSerializer(Preset.serializer()), s.workTemplates))
            .putBoolean("activeWork", s.activeWork)
            .putString("chatModel", s.chatModel)
            .putString("chatThinking", s.chatThinking?.name)
            .putString("workModel", s.workModel)
            .putString("workThinking", s.workThinking.name)
            .putFloat("workCostLimit5", s.workCostLimit.toFloat())
            .putLong("quotaFiveHours", s.quotaFiveHours)
            .putLong("quotaWeek", s.quotaWeek)
            .putBoolean("thinkSummary", s.thinkSummary)
            .putBoolean("summaryCollapsed", s.summaryCollapsed)
            .putInt("compressTokens2", s.compressTokens.coerceIn(COMPRESS_MIN, COMPRESS_MAX))
            .putBoolean("memoryEnabled", s.memoryEnabled)
            .putBoolean("dreamEnabled", s.dreamEnabled)
            .putBoolean("chatReview", s.chatReview)
            .putBoolean("proactive", s.proactive)
            .putString("userName", s.userName)
            .putString("aboutMe", s.aboutMe)
            .putString("replyStyle", s.replyStyle)
            .putStringSet("disabledSkills", s.disabledSkills)
            .putString("customSkills", json.encodeToString(ListSerializer(Skill.serializer()), s.customSkills))
            .putFloat("fontScale", s.fontScale)
            .putString("fontChoice", s.fontChoice)
            .putBoolean("bizStarts", s.bizStarts)
            .putBoolean("linuxSandbox", s.linuxSandbox)
            .putInt("quietStart", s.quietStart)
            .putInt("quietEnd", s.quietEnd)
            .putBoolean("dsVoice", s.dsVoice)
            .putString("dsVoiceId", s.dsVoiceId)
            .putBoolean("tourAsked", s.tourAsked)
            .putString("voiceInput", s.voiceInput)
            .apply { if (s.tabBar == null) remove("tabBar") else putString("tabBar", json.encodeToString(ListSerializer(String.serializer()), s.tabBar)) }
            .putString("pinnedPages", json.encodeToString(ListSerializer(String.serializer()), s.pinnedPages))
            .putString("drawerOrder", json.encodeToString(ListSerializer(String.serializer()), s.drawerOrder))
            .putString("accent", s.accent)
            .putBoolean("bubbleAccent", s.bubbleAccent)
            .putBoolean("richMotion", s.richMotion)
            .putBoolean("appLock", s.appLock)
            .putString("providers", Secrets.seal(json.encodeToString(ListSerializer(Provider.serializer()), s.providers)))
            .putFloat("monthlyBudget", s.monthlyBudget.toFloat())
            .putString("fallbackModels", json.encodeToString(ListSerializer(String.serializer()), s.fallbackModels))
            .putString("backgroundModel", s.backgroundModel)
            .putString("subagentModel", s.subagentModel)
            .putLong("fullAuthUntil", s.fullAuthUntil)
            .remove("mail")
            .putString("mails", Secrets.seal(json.encodeToString(ListSerializer(MailAccount.serializer()), s.mails)))
            .putString("alwaysAllow", json.encodeToString(ListSerializer(AllowRule.serializer()), s.alwaysAllow))
            .putString("mcpServers", Secrets.seal(json.encodeToString(ListSerializer(McpServer.serializer()), s.mcpServers)))
            .putString("packs", Secrets.seal(json.encodeToString(ListSerializer(com.jack.ai.data.packs.InstalledPack.serializer()), s.packs)))
            .putBoolean("proxyEnabled", s.proxyEnabled)
            .putString("proxySub", Secrets.seal(s.proxySub))
            .putString("proxyNodes", Secrets.seal(json.encodeToString(ListSerializer(ProxyNode.serializer()), s.proxyNodes)))
            .putString("proxyNode", s.proxyNode)
            .putString("proxyOpenAi", s.proxyOpenAi)
            .putString("proxyEntry", s.proxyEntry)
            .putString("proxyApps", json.encodeToString(ListSerializer(String.serializer()), s.proxyApps))
            .putBoolean("proxyAppsOn", s.proxyAppsOn)
            .putBoolean("proxyHardened", s.proxyHardened)
            .putString("appIcon", s.appIcon)
            .putString("notionToken", Secrets.seal(s.notionToken))
            .putString("githubToken", Secrets.seal(s.githubToken))
            .putBoolean("autoUpdate", s.autoUpdate)
            .putBoolean("updateWifiOnly", s.updateWifiOnly)
            .putBoolean("wechatWatch", s.wechatWatch)
            .putString("wechatSkip", s.wechatSkip)
            .putBoolean("linksInApp", s.linksInApp)
            .putString("phoneFolders", json.encodeToString(ListSerializer(PhoneFolder.serializer()), s.phoneFolders))
            .putString("localModel", s.localModel)
            .putBoolean("localPrefer", s.localPrefer)
            .putBoolean("localLlm", s.localLlm)
            .putString("phoneApps", json.encodeToString(ListSerializer(String.serializer()), s.phoneApps))
            .putBoolean("floatBall", s.floatBall)
            .putBoolean("phoneBackground", s.phoneBackground)
            .putString("phonePace", s.phonePace.name)
            .putBoolean("noticeWatch", s.noticeWatch)
            .putString("noticeSkip", json.encodeToString(ListSerializer(String.serializer()), s.noticeSkip))
            .putBoolean("contactsOn", s.contactsOn)
            .putBoolean("locationOn", s.locationOn)
            .putBoolean("usageOn", s.usageOn)
            .putBoolean("remoteOn", s.remoteOn)
            .putString("remoteUrl", s.remoteUrl)
            .putString("remoteKey", Secrets.seal(s.remoteKey))
            .putBoolean("remotePhone", s.remotePhone)
            .apply()
        com.jack.ai.api.Net.apply(s)
        com.jack.ai.a11y.KaviAccessibility.apply(s)
        settingsChanged.tryEmit(s)
        Unit
    }
}
