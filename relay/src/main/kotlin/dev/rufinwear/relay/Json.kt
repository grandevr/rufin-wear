package dev.rufinwear.relay

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

// Rufin adds fields from release to release, so everything here reads leniently: what is missing or of another
// shape is null, never a failure.

internal fun JsonObject.obj(name: String): JsonObject? = value(name) as? JsonObject
internal fun JsonObject.list(name: String): List<JsonObject> = (value(name) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
internal fun JsonObject.text(name: String): String? = (value(name) as? JsonPrimitive)?.content
internal fun JsonObject.long(name: String): Long? = (value(name) as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
internal fun JsonObject.number(name: String): Double? = (value(name) as? JsonPrimitive)?.doubleOrNull
internal fun JsonObject.flag(name: String): Boolean = (value(name) as? JsonPrimitive)?.booleanOrNull == true
