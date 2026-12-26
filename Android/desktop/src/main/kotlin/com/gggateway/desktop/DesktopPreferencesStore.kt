package com.gggateway.desktop

import com.gggateway.gateway.GatewayPreferences
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class DesktopPreferencesStore(private val file: File) {
    companion object {
        private val codec = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }
    }

    fun loadOrCreate(): GatewayPreferences {
        if (!file.isFile) {
            val initial = GatewayPreferences()
            save(initial)
            return initial
        }
        val raw = file.readText(Charsets.UTF_8)
        val parsed = codec.decodeFromString<GatewayPreferences>(raw)
        return parsed.copy(config = parsed.config.normalized())
    }

    @Synchronized
    fun save(preferences: GatewayPreferences) {
        file.parentFile?.mkdirs()
        val payload = codec.encodeToString(preferences)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(payload, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
