package com.gggateway.desktop

import com.gggateway.gateway.Account
import com.gggateway.gateway.GatewayConfig
import com.gggateway.gateway.GatewayPreferences
import kotlinx.serialization.json.JsonArray
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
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
                config = created.config.copy(port = 19090, keepOnDisconnect = true, unwrapReplyToolCalls = true),
                accounts = listOf(Account(id = "a1", label = "测试账号", signedIn = true)),
            )
            store.save(updated)

            val reloaded = store.loadOrCreate()
            assertEquals(19090, reloaded.config.port)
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
}
