package com.gggateway.desktop

import com.gggateway.gateway.Account
import com.gggateway.gateway.GatewayConfig
import com.gggateway.gateway.RecoveryCacheStore
import kotlinx.serialization.json.JsonArray
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopPreferencesStoreTest {
    @Test
    fun roundTripsPreferencesToDisk() {
        val dir = Files.createTempDirectory("gggateway-desktop-prefs").toFile()
        try {
            val store = DesktopPreferencesStore(dir.resolve("preferences.json"))
            val created = store.loadOrCreate()
            assertEquals(GatewayConfig.DEFAULT_PORT, created.config.port)

            val updated = created.copy(
                config = created.config.copy(
                    port = 19090,
                    keepOnDisconnect = true,
                    unwrapReplyToolCalls = true,
                    recoveryMaxSlots = 25,
                    recoveryLimitMB = 128,
                    recoveryRetentionHours = 72,
                    saveCaptures = true,
                ),
                accounts = listOf(Account(id = "a1", label = "测试账号", signedIn = true)),
            )
            store.save(updated)

            val reloaded = store.loadOrCreate()
            assertEquals(19090, reloaded.config.port)
            assertEquals(25, reloaded.config.recoveryMaxSlots)
            assertEquals(128, reloaded.config.recoveryLimitMB)
            assertEquals(72, reloaded.config.recoveryRetentionHours)
            assertTrue(reloaded.config.saveCaptures)
            assertEquals(1, reloaded.accounts.size)
            assertEquals("测试账号", reloaded.accounts.single().label)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun filtersCdpCookiesToAllowedGoogleDomains() {
        val raw = JsonArray(
            listOf(
                objectOf(
                    "name" to value("SAPISID"),
                    "value" to value("abc123"),
                    "domain" to value(".google.com"),
                    "path" to value("/"),
                    "secure" to value(true),
                    "httpOnly" to value(false),
                ),
                objectOf(
                    "name" to value("evil"),
                    "value" to value("nope"),
                    "domain" to value(".example.com"),
                    "path" to value("/"),
                ),
            ),
        )
        val seeds = ChromeLocator.cdpCookiesToSeeds(raw)
        assertEquals(1, seeds.size)
        assertEquals("SAPISID", seeds.single().name)
        assertTrue(seeds.single().secure)
    }

    @Test
    fun classifiesLanHotspotAndFiltersVirtualAdapters() {
        val wifi = NetworkAddressClassifier.classify("192.168.1.105", "wlan0", "Intel(R) Wi-Fi 6E AX211")
        assertNotNull(wifi)
        assertEquals("lan", wifi.group)

        val hotspot = NetworkAddressClassifier.classify("192.168.137.1", "wlan2", "Microsoft Wi-Fi Direct Virtual Adapter #2")
        assertNotNull(hotspot)
        assertEquals("hotspot", hotspot.group)

        assertNull(NetworkAddressClassifier.classify("192.168.153.1", "eth4", "VMware Virtual Ethernet Adapter for VMnet8"))
        assertNull(NetworkAddressClassifier.classify("172.24.160.1", "eth5", "Hyper-V Virtual Ethernet Adapter (WSL)"))
        assertNull(NetworkAddressClassifier.classify("198.18.0.1", "utun0", "Meta"))
        assertNull(NetworkAddressClassifier.classify("100.64.0.2", "tailscale0", "Tailscale Tunnel"))
        assertNull(NetworkAddressClassifier.classify("10.0.0.2", "tun0", "Clash Meta TUN"))
        assertNull(NetworkAddressClassifier.classify("169.254.12.34", "eth1", "Realtek PCIe GbE"))
    }

    @Test
    fun prunesRecoveryCacheByRetentionSlotsAndRespectsLocks() {
        val dir = Files.createTempDirectory("gggateway-recovery-prune").toFile()
        try {
            var now = 1_000_000_000L
            val cfg = GatewayConfig(recoveryMaxSlots = 2, recoveryLimitMB = 50, recoveryRetentionHours = 2)
            val store = RecoveryCacheStore(
                file = dir.resolve("recovery-cache.json"),
                clockMs = { now },
                config = { cfg },
            )
            store.start("r1", "gemini-2.5-pro")
            store.append("r1", "first", "")
            store.finish("r1")
            store.toggleLock("r1")

            now += 1_000L
            store.start("r2", "gemini-2.5-pro")
            store.append("r2", "second", "")
            store.finish("r2")

            now += 3 * 3_600_000L
            store.prune()
            val afterExpire = store.entries.value.map { it.id }
            assertEquals(listOf("r1"), afterExpire)

            store.start("r3", "gemini-2.5-pro")
            store.append("r3", "third", "")
            store.finish("r3")
            now += 1_000L
            store.start("r4", "gemini-2.5-pro")
            store.append("r4", "fourth", "")
            store.finish("r4")

            val afterCap = store.entries.value.map { it.id }.toSet()
            assertEquals(setOf("r1", "r4"), afterCap)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun classifiesAnonymousPreflightResponsesSafely() {
        assertTrue(DesktopChromeSigner.classifyPreflightResponse(200, "https://aistudio.google.com/", "<html>ok</html>").ok)
        assertTrue(DesktopChromeSigner.classifyPreflightResponse(302, "https://accounts.google.com/ServiceLogin", "").ok)

        val sorry = DesktopChromeSigner.classifyPreflightResponse(200, "https://www.google.com/sorry/index", "")
        assertTrue(!sorry.ok)

        val captcha = DesktopChromeSigner.classifyPreflightResponse(200, "https://aistudio.google.com/", "Our systems have detected unusual traffic")
        assertTrue(!captcha.ok)

        val region = DesktopChromeSigner.classifyPreflightResponse(200, "https://aistudio.google.com/available-regions", "")
        assertTrue(!region.ok)

        val forbidden = DesktopChromeSigner.classifyPreflightResponse(403, "https://aistudio.google.com/", "")
        assertTrue(!forbidden.ok)

        val serverErr = DesktopChromeSigner.classifyPreflightResponse(503, "https://aistudio.google.com/", "")
        assertTrue(!serverErr.ok)
    }
}
