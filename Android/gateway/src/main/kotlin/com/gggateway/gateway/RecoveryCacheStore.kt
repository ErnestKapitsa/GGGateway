package com.gggateway.gateway

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Serializable
enum class RecoveryCacheStatus(val label: String) {
    GENERATING("生成中"),
    CONTINUING("后台续跑中"),
    COMPLETED("已完成"),
    PARTIAL("部分抢救"),
    FAILED("失败");

    val isActive: Boolean
        get() = this == GENERATING || this == CONTINUING
}

@Serializable
data class RecoveryCacheEntry(
    val id: String,
    val createdAt: Long,
    val updatedAt: Long,
    val model: String,
    val accountLabel: String = "",
    val status: RecoveryCacheStatus = RecoveryCacheStatus.GENERATING,
    val disconnected: Boolean = false,
    val content: String = "",
    val reasoning: String = "",
    val errorMessage: String? = null,
    val locked: Boolean = false,
) {
    val contentLength: Int get() = content.length
    val reasoningLength: Int get() = reasoning.length
    val hasContent: Boolean get() = content.isNotBlank()
    val hasReasoning: Boolean get() = reasoning.isNotBlank()
}

@Serializable
private data class RecoveryCacheSnapshot(
    val version: Int = 1,
    val entries: List<RecoveryCacheEntry> = emptyList(),
)

class RecoveryCacheStore(
    private val file: File,
    val maxSlots: Int = DEFAULT_MAX_SLOTS,
    private val maxCharsPerEntry: Int = DEFAULT_MAX_CHARS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val publishIntervalMs: Long = 350L,
    private val config: (() -> GatewayConfig)? = null,
) {
    companion object {
        const val DEFAULT_MAX_SLOTS = 10
        const val DEFAULT_LIMIT_MB = 50
        const val DEFAULT_RETENTION_HOURS = 168
        const val DEFAULT_MAX_CHARS = 2 * 1024 * 1024
        private val codec = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
        }
    }

    private class ActiveBuffer(
        var entry: RecoveryCacheEntry,
        val content: StringBuilder = StringBuilder(),
        val reasoning: StringBuilder = StringBuilder(),
        var lastPublishAt: Long = 0L,
    ) {
        fun materialize(now: Long): RecoveryCacheEntry {
            entry = entry.copy(
                updatedAt = now,
                content = content.toString(),
                reasoning = reasoning.toString(),
            )
            return entry
        }
    }

    private val lock = ReentrantLock()
    private val active = linkedMapOf<String, ActiveBuffer>()
    private val finished = mutableListOf<RecoveryCacheEntry>()
    private val updates = MutableStateFlow<List<RecoveryCacheEntry>>(emptyList())
    val entries = updates.asStateFlow()
    private val pendingReplay = MutableStateFlow<String?>(null)
    val pendingReplayId = pendingReplay.asStateFlow()

    fun load() {
        val loaded = runCatching {
            if (!file.exists()) return@runCatching emptyList()
            codec.decodeFromString<RecoveryCacheSnapshot>(file.readText(Charsets.UTF_8)).entries
        }.getOrDefault(emptyList())

        var mutated = false
        val recovered = loaded.map { item ->
            if (item.status.isActive) {
                mutated = true
                val nextStatus = if (item.hasContent || item.hasReasoning) {
                    RecoveryCacheStatus.PARTIAL
                } else {
                    RecoveryCacheStatus.FAILED
                }
                item.copy(
                    status = nextStatus,
                    errorMessage = item.errorMessage ?: "应用异常中断，已保留已生成内容。",
                )
            } else {
                item
            }
        }

        lock.withLock {
            finished.clear()
            finished.addAll(recovered.sortedByDescending { it.updatedAt })
            trimFinishedLocked()
            publishLocked()
            if (mutated) persistLocked()
        }
    }

    fun start(id: String, model: String, accountLabel: String = "") {
        val now = clockMs()
        lock.withLock {
            val initial = RecoveryCacheEntry(
                id = id,
                createdAt = now,
                updatedAt = now,
                model = model,
                accountLabel = accountLabel,
                status = RecoveryCacheStatus.GENERATING,
            )
            active[id] = ActiveBuffer(initial, lastPublishAt = now)
            publishLocked()
        }
    }

    fun updateAccount(id: String, accountLabel: String) {
        if (accountLabel.isBlank()) return
        lock.withLock {
            val buffer = active[id] ?: return
            if (buffer.entry.accountLabel != accountLabel) {
                buffer.entry = buffer.entry.copy(accountLabel = accountLabel)
                publishLocked()
            }
        }
    }

    fun append(id: String, textDelta: String, thoughtDelta: String) {
        if (textDelta.isEmpty() && thoughtDelta.isEmpty()) return
        val now = clockMs()
        lock.withLock {
            val buffer = active[id] ?: return
            if (textDelta.isNotEmpty() && buffer.content.length < maxCharsPerEntry) {
                val room = maxCharsPerEntry - buffer.content.length
                buffer.content.append(if (textDelta.length <= room) textDelta else textDelta.substring(0, room))
            }
            if (thoughtDelta.isNotEmpty() && buffer.reasoning.length < maxCharsPerEntry) {
                val room = maxCharsPerEntry - buffer.reasoning.length
                buffer.reasoning.append(if (thoughtDelta.length <= room) thoughtDelta else thoughtDelta.substring(0, room))
            }
            if (now - buffer.lastPublishAt >= publishIntervalMs) {
                buffer.lastPublishAt = now
                buffer.materialize(now)
                publishLocked()
            }
        }
    }

    fun markContinuing(id: String) {
        val now = clockMs()
        lock.withLock {
            val buffer = active[id] ?: return
            buffer.entry = buffer.entry.copy(
                status = RecoveryCacheStatus.CONTINUING,
                disconnected = true,
            )
            buffer.lastPublishAt = now
            buffer.materialize(now)
            publishLocked()
        }
    }

    fun finish(id: String, errorMessage: String? = null) {
        val now = clockMs()
        lock.withLock {
            val buffer = active.remove(id) ?: return
            val snapshot = buffer.materialize(now)
            val finalStatus = when {
                errorMessage.isNullOrBlank() -> RecoveryCacheStatus.COMPLETED
                snapshot.hasContent || snapshot.hasReasoning -> RecoveryCacheStatus.PARTIAL
                else -> RecoveryCacheStatus.FAILED
            }
            val completed = snapshot.copy(
                status = finalStatus,
                errorMessage = errorMessage?.takeIf(String::isNotBlank),
            )
            // Skip storing empty failed entries that never disconnected to keep the 10 slots clean.
            if (completed.status == RecoveryCacheStatus.FAILED && !completed.disconnected && !completed.hasContent && !completed.hasReasoning) {
                publishLocked()
                return
            }
            finished.removeAll { it.id == id }
            finished.add(0, completed)
            trimFinishedLocked()
            publishLocked()
            persistLocked()
        }
    }

    fun toggleLock(id: String) {
        lock.withLock {
            val activeBuf = active[id]
            if (activeBuf != null) {
                activeBuf.entry = activeBuf.entry.copy(locked = !activeBuf.entry.locked)
                publishLocked()
                return
            }
            val idx = finished.indexOfFirst { it.id == id }
            if (idx >= 0) {
                finished[idx] = finished[idx].copy(locked = !finished[idx].locked)
                publishLocked()
                persistLocked()
            }
        }
    }

    fun delete(id: String) {
        lock.withLock {
            val removed = finished.removeAll { it.id == id }
            if (pendingReplay.value == id) pendingReplay.value = null
            if (removed) {
                publishLocked()
                persistLocked()
            }
        }
    }

    fun clearUnlocked() {
        lock.withLock {
            val removed = finished.removeAll { !it.locked }
            syncPendingReplayLocked()
            if (removed) {
                publishLocked()
                persistLocked()
            }
        }
    }

    fun clearAll() {
        lock.withLock {
            if (finished.isNotEmpty()) {
                finished.clear()
                syncPendingReplayLocked()
                publishLocked()
                persistLocked()
            }
        }
    }

    private fun syncPendingReplayLocked() {
        val armed = pendingReplay.value ?: return
        val exists = active.containsKey(armed) || finished.any { it.id == armed }
        if (!exists) pendingReplay.value = null
    }

    fun get(id: String): RecoveryCacheEntry? = lock.withLock {
        active[id]?.entry ?: finished.firstOrNull { it.id == id }
    }

    fun togglePendingReplay(id: String): Boolean = lock.withLock {
        if (pendingReplay.value == id) {
            pendingReplay.value = null
            return@withLock false
        }
        val entry = finished.firstOrNull { it.id == id } ?: active[id]?.entry ?: return@withLock false
        if (!entry.hasContent && !entry.hasReasoning) return@withLock false
        pendingReplay.value = id
        true
    }

    fun clearPendingReplay(id: String? = null) = lock.withLock {
        if (id == null || pendingReplay.value == id) {
            pendingReplay.value = null
        }
    }

    fun consumePendingReplay(model: String? = null): RecoveryCacheEntry? = lock.withLock {
        val id = pendingReplay.value ?: return@withLock null
        val entry = finished.firstOrNull { it.id == id } ?: active[id]?.entry
        if (entry == null || (!entry.hasContent && !entry.hasReasoning)) {
            pendingReplay.value = null
            return@withLock null
        }
        val requestedModel = model?.trim()?.takeIf(String::isNotEmpty)
        val entryModel = entry.model.trim()
        if (requestedModel != null && entryModel.isNotEmpty() && !entryModel.equals(requestedModel, ignoreCase = true)) {
            return@withLock null
        }
        pendingReplay.value = null
        entry
    }

    fun prune(): Boolean = lock.withLock {
        val changed = trimFinishedLocked()
        if (changed) {
            publishLocked()
            persistLocked()
        }
        changed
    }

    fun storageBytes(): Long = lock.withLock {
        if (file.isFile) file.length() else finished.sumOf(::estimateEntryBytes)
    }

    private fun estimateEntryBytes(entry: RecoveryCacheEntry): Long =
        entry.content.toByteArray(Charsets.UTF_8).size.toLong() +
            entry.reasoning.toByteArray(Charsets.UTF_8).size.toLong() +
            entry.errorMessage.orEmpty().toByteArray(Charsets.UTF_8).size.toLong() +
            256L

    private fun trimFinishedLocked(): Boolean {
        var changed = false
        val cfg = config?.invoke()
        val cap = (cfg?.recoveryMaxSlots ?: maxSlots).coerceIn(1, 200)

        // 1. Evict expired unlocked entries when dynamic retention config is provided.
        if (cfg != null) {
            val retentionHours = cfg.recoveryRetentionHours.coerceIn(1, 24 * 365)
            val cutoffMs = clockMs() - retentionHours * 3_600_000L
            if (finished.removeAll { !it.locked && it.updatedAt < cutoffMs }) {
                changed = true
            }
        }

        // 2. Enforce max slot count (prefer evicting oldest unlocked entries).
        while (finished.size > cap) {
            val evictIndex = finished.indexOfLast { !it.locked }
            if (evictIndex >= 0) {
                finished.removeAt(evictIndex)
            } else {
                finished.removeAt(finished.lastIndex)
            }
            changed = true
        }

        // 3. Enforce total byte capacity when dynamic retention config is provided.
        if (cfg != null) {
            val limitBytes = cfg.recoveryLimitMB.coerceIn(1, 1024) * 1024L * 1024L
            var totalBytes = finished.sumOf(::estimateEntryBytes)
            while (finished.size > 1 && totalBytes > limitBytes) {
                val evictIndex = finished.indexOfLast { !it.locked }.takeIf { it >= 0 } ?: finished.lastIndex
                totalBytes -= estimateEntryBytes(finished.removeAt(evictIndex))
                changed = true
            }
        }

        syncPendingReplayLocked()
        return changed
    }

    private fun publishLocked() {
        val live = active.values.map { it.entry }.sortedByDescending { it.createdAt }
        val saved = finished.sortedByDescending { it.createdAt }
        updates.value = live + saved
    }

    private fun persistLocked() {
        runCatching {
            file.parentFile?.mkdirs()
            val payload = codec.encodeToString(RecoveryCacheSnapshot(entries = finished.toList()))
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}

private val REPLY_TOOL_CONTENT_KEYS = listOf(
    "game_content",
    "content",
    "reply",
    "response",
    "story",
    "narrative",
    "text",
    "message",
    "body",
    "output",
)

private val REPLY_TOOL_THOUGHT_KEYS = listOf(
    "think_nya",
    "reasoning_content",
    "reasoning",
    "thinking",
    "thought",
    "think",
)

internal fun extractReplyToolCall(part: JsonObject): Pair<String, String>? {
    val call = part["functionCall"] as? JsonObject ?: return null
    val args = call["args"] as? JsonObject ?: return null
    val name = call["name"].text.orEmpty().lowercase()

    val explicitGameContent = args["game_content"].text?.takeIf(String::isNotEmpty)
    val contentEntry = if (explicitGameContent != null) {
        "game_content" to explicitGameContent
    } else {
        REPLY_TOOL_CONTENT_KEYS.firstNotNullOfOrNull { key ->
            args[key].text?.takeIf(String::isNotEmpty)?.let { key to it }
        }
    }
    val thoughtEntry = REPLY_TOOL_THOUGHT_KEYS.firstNotNullOfOrNull { key ->
        if (key == contentEntry?.first) null
        else args[key].text?.takeIf(String::isNotEmpty)?.let { key to it }
    } ?: args.entries.firstNotNullOfOrNull { (key, value) ->
        val lower = key.lowercase()
        if (key == contentEntry?.first) null
        else if ("think" in lower || "thought" in lower || "reason" in lower) {
            value.text?.takeIf(String::isNotEmpty)?.let { key to it }
        } else null
    }

    val isReplyWrapper = explicitGameContent != null ||
        name.contains("reply") ||
        name.contains("respond") ||
        name.contains("game_output") ||
        name.contains("story_output")
    if (!isReplyWrapper) return null

    val content = contentEntry?.second.orEmpty()
    val thought = thoughtEntry?.second.orEmpty()
    if (content.isEmpty() && thought.isEmpty()) return null
    return content to thought
}

internal fun extractChunkTextAndThought(chunk: GenerationChunk): Pair<String, String> {
    if (chunk.parts.isEmpty()) return "" to ""
    val content = StringBuilder()
    val thought = StringBuilder()
    for (part in chunk.parts) {
        val isThought = part["thought"].boolean == true
        val text = part["text"].text
        if (isThought) {
            if (!text.isNullOrEmpty()) thought.append(text)
        } else {
            val toolReply = extractReplyToolCall(part)
            when {
                !text.isNullOrEmpty() -> content.append(text)
                toolReply != null -> {
                    if (toolReply.first.isNotEmpty()) content.append(toolReply.first)
                    if (toolReply.second.isNotEmpty()) thought.append(toolReply.second)
                }
                !part["executableCode"]["code"].text.isNullOrEmpty() -> {
                    content.append("\n```python\n").append(part["executableCode"]["code"].text).append("\n```\n")
                }
                !part["codeExecutionResult"]["output"].text.isNullOrEmpty() -> {
                    content.append("\n```\n").append(part["codeExecutionResult"]["output"].text).append("\n```\n")
                }
            }
        }
    }
    return content.toString() to thought.toString()
}
