package com.gggateway.gateway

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
}
