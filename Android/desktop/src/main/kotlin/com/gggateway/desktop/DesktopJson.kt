package com.gggateway.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

internal const val DESKTOP_FALLBACK_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

private val desktopJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private val domainLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

internal fun parseDesktopJson(raw: String): JsonElement = desktopJson.parseToJsonElement(raw)

internal val JsonElement?.text: String? get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
internal val JsonElement?.integer: Int? get() = (this as? JsonPrimitive)?.intOrNull
internal val JsonElement?.number: Double? get() = (this as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
internal val JsonElement?.boolean: Boolean? get() = (this as? JsonPrimitive)?.booleanOrNull
internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)

internal fun value(text: String?) = text?.let(::JsonPrimitive)
internal fun value(number: Number?) = number?.let(::JsonPrimitive)
internal fun value(boolean: Boolean?) = boolean?.let(::JsonPrimitive)

internal fun objectOf(vararg fields: Pair<String, JsonElement?>) = JsonObject(
    buildMap {
        fields.forEach { (key, field) -> if (field != null) put(key, field) }
    },
)

internal fun isAllowedGoogleDomain(domain: String): Boolean {
    val host = domain.removePrefix(".").lowercase()
    return (host == "google.com" || host.endsWith(".google.com")) &&
        host.length <= 253 && host.split('.').all(domainLabel::matches)
}
