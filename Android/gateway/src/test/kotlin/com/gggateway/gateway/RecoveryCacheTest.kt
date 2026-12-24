package com.gggateway.gateway

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RecoveryCacheTest {

    @Test
    fun keepsAtMostTenSlotsAndProtectsLockedEntries() {
        val dir = Files.createTempDirectory("recovery-cache-test").toFile()
        try {
            var now = 1_000L
            val store = RecoveryCacheStore(
                file = dir.resolve("recovery-cache.json"),
                maxSlots = 10,
                clockMs = { now += 100L; now },
                publishIntervalMs = 0L,
            )

            for (i in 1..12) {
                val id = "req-$i"
                store.start(id, "pg-gemini-2.5-pro", "账号A")
                store.append(id, "正文内容 $i", "思考 $i")
                if (i == 1) store.toggleLock(id)
                store.finish(id)
            }

            val list = store.entries.value
            assertEquals(10, list.size)
            assertTrue(list.any { it.id == "req-1" && it.locked }, "Locked entry must survive eviction")
            assertFalse(list.any { it.id == "req-2" }, "Oldest unlocked entry should be evicted")
            assertFalse(list.any { it.id == "req-3" }, "Second oldest unlocked entry should be evicted")
            assertTrue(list.any { it.id == "req-12" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun persistsAcrossReloadAndSalvagesPartialOnError() {
        val dir = Files.createTempDirectory("recovery-cache-reload").toFile()
        val file = dir.resolve("recovery-cache.json")
        try {
            var now = 2_000L
            val store = RecoveryCacheStore(file = file, clockMs = { now += 50L; now }, publishIntervalMs = 0L)
            store.start("r1", "pg-gemini-2.5-pro", "主号")
            store.append("r1", "第一段正文", "思考碎片")
            store.markContinuing("r1")
            store.append("r1", "第二段正文", "")
            store.finish("r1", errorMessage = "上游连接中断")

            val saved = store.get("r1")
            assertNotNull(saved)
            assertEquals(RecoveryCacheStatus.PARTIAL, saved.status)
            assertTrue(saved.disconnected)
            assertEquals("第一段正文第二段正文", saved.content)
            assertEquals("思考碎片", saved.reasoning)

            val reloaded = RecoveryCacheStore(file = file)
            reloaded.load()
            val after = reloaded.get("r1")
            assertNotNull(after)
            assertEquals(RecoveryCacheStatus.PARTIAL, after.status)
            assertEquals("第一段正文第二段正文", after.content)
            assertEquals("思考碎片", after.reasoning)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun clearUnlockedPreservesLockedEntries() {
        val dir = Files.createTempDirectory("recovery-cache-clear").toFile()
        try {
            val store = RecoveryCacheStore(file = dir.resolve("recovery-cache.json"), publishIntervalMs = 0L)
            store.start("a", "pg-model")
            store.append("a", "保留内容", "")
            store.finish("a")
            store.toggleLock("a")

            store.start("b", "pg-model")
            store.append("b", "可清理内容", "")
            store.finish("b")

            store.clearUnlocked()
            val remaining = store.entries.value
            assertEquals(1, remaining.size)
            assertEquals("a", remaining.single().id)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun extractsAndUnwrapsReplyToolCallContentAndThought() = runBlocking {
        val part = objectOf(
            "functionCall" to objectOf(
                "name" to value("soliumbra_reply"),
                "args" to objectOf(
                    "game_content" to value("<game>第五十八章正文</game>"),
                    "think_nya" to value("喵呼呼思考过程"),
                ),
            ),
        )
        val chunk = GenerationChunk(parts = listOf(part), finish = "STOP")
        val (text, thought) = extractChunkTextAndThought(chunk)
        assertEquals("<game>第五十八章正文</game>", text)
        assertEquals("喵呼呼思考过程", thought)

        val spec = ModelSpec("pg-gemini-helium", CatalogModel("gemini-helium"))
        val streamConv = ResponseConversion(
            ApiProtocol.OPENAI,
            spec,
            stream = true,
            includeUsage = false,
            includeGrounding = false,
            capture = false,
            signatures = ThoughtSignatures(),
            unwrapReplyToolCalls = true,
        )
        val events = mutableListOf<OutputEvent>()
        streamConv.accept(chunk) { events.add(it) }
        streamConv.finish { events.add(it) }
        assertTrue(events.any { it.body["choices"][0]["delta"]["reasoning_content"].text == "喵呼呼思考过程" })
        assertTrue(events.any { it.body["choices"][0]["delta"]["content"].text == "<game>第五十八章正文</game>" })
        assertEquals("stop", events.last().body["choices"][0]["finish_reason"].text)

        val syncConv = ResponseConversion(
            ApiProtocol.OPENAI,
            spec,
            stream = false,
            includeUsage = false,
            includeGrounding = false,
            capture = false,
            signatures = ThoughtSignatures(),
            unwrapReplyToolCalls = true,
        )
        syncConv.accept(chunk) {}
        val resp = assertNotNull(syncConv.clientResponse())
        assertEquals("<game>第五十八章正文</game>", resp["choices"][0]["message"]["content"].text)
        assertEquals("喵呼呼思考过程", resp["choices"][0]["message"]["reasoning_content"].text)
        assertEquals("stop", resp["choices"][0]["finish_reason"].text)
    }

    @Test
    fun armsAndConsumesPendingReplayOnce() {
        val dir = Files.createTempDirectory("recovery-cache-replay").toFile()
        try {
            val store = RecoveryCacheStore(file = dir.resolve("recovery-cache.json"), publishIntervalMs = 0L)
            store.start("r1", "pg-gemini-helium")
            store.append("r1", "缓存正文", "缓存思考")
            store.finish("r1")

            assertTrue(store.togglePendingReplay("r1"))
            assertEquals("r1", store.pendingReplayId.value)

            val consumed = store.consumePendingReplay("pg-gemini-helium")
            assertNotNull(consumed)
            assertEquals("缓存正文", consumed.content)
            assertEquals("缓存思考", consumed.reasoning)
            assertEquals(null, store.pendingReplayId.value)
            assertEquals(null, store.consumePendingReplay("pg-gemini-helium"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pendingReplayOnlyConsumesMatchingModel() {
        val dir = Files.createTempDirectory("recovery-cache-replay-model").toFile()
        try {
            val store = RecoveryCacheStore(file = dir.resolve("recovery-cache.json"), publishIntervalMs = 0L)
            store.start("r1", "pg-gemini-3-pro-preview")
            store.append("r1", "主剧情正文", "主剧情思考")
            store.finish("r1")

            assertTrue(store.togglePendingReplay("r1"))
            assertEquals("r1", store.pendingReplayId.value)

            // Different model (e.g. summary plugin using flash) must not steal or clear the armed replay.
            assertEquals(null, store.consumePendingReplay("pg-gemini-3-flash-preview"))
            assertEquals("r1", store.pendingReplayId.value)

            // Matching model consumes it once (case-insensitive).
            val consumed = store.consumePendingReplay("PG-GEMINI-3-PRO-PREVIEW")
            assertNotNull(consumed)
            assertEquals("主剧情正文", consumed.content)
            assertEquals(null, store.pendingReplayId.value)
        } finally {
            dir.deleteRecursively()
        }
    }
}
