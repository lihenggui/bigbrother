/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.core.data.bbd

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal val bbdJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
}

internal fun parseJsonObject(raw: String): JsonObject = bbdJson.parseToJsonElement(raw).requireObject()

internal fun parseJsonArray(raw: String): JsonArray = bbdJson.parseToJsonElement(raw).requireArray()

internal fun JsonElement.requireObject(): JsonObject = this as? JsonObject ?: throw SerializationException("expected JSON object")

internal fun JsonElement.requireArray(): JsonArray = this as? JsonArray ?: throw SerializationException("expected JSON array")

internal fun JsonObject.requireString(key: String): String {
    val primitive = this[key] as? JsonPrimitive ?: throw SerializationException("missing $key")
    if (!primitive.isString) throw SerializationException("expected string for $key")
    return primitive.content
}
