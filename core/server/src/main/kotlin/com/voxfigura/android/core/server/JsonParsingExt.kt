package com.voxfigura.android.core.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.util.Base64

internal fun JsonElement?.asJsonObjectOrNull(): JsonObject? = this as? JsonObject

internal fun JsonElement?.asJsonArrayOrNull(): JsonArray? = this as? JsonArray

internal fun JsonElement?.asJsonPrimitiveOrNull(): JsonPrimitive? =
    (this as? JsonPrimitive)?.takeIf { it !is JsonNull }

internal fun JsonElement?.stringOrNull(): String? =
    asJsonPrimitiveOrNull()?.content

internal fun JsonElement?.doubleOrNull(): Double? =
    asJsonPrimitiveOrNull()?.doubleOrNull

internal fun JsonElement?.intOrNull(): Int? =
    asJsonPrimitiveOrNull()?.intOrNull

internal fun JsonElement?.booleanOrNull(): Boolean? =
    asJsonPrimitiveOrNull()?.booleanOrNull

internal fun decodeBase64Strict(raw: String?): ByteArray? {
    if (raw.isNullOrBlank()) return null
    val trimmed = raw.trim()
    val payload = if (trimmed.startsWith("data:", ignoreCase = true)) {
        val comma = trimmed.indexOf(',')
        if (comma < 0) return null
        val header = trimmed.substring(0, comma)
        if (!header.contains(";base64", ignoreCase = true)) return null
        trimmed.substring(comma + 1)
    } else {
        trimmed
    }
    val compact = payload.filterNot { it.isWhitespace() }
    if (compact.isEmpty()) return null
    return runCatching { Base64.getDecoder().decode(compact) }.getOrNull()
}
