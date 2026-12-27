// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace.backup

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** The stored values as they were before a restore; null in [settings] is a key without a value. */
data class RestoreJournal(val preferences: Map<String, Any>, val settings: Map<String, String?>) {
    fun encode(): ByteArray = JsonObject().apply {
        // Each type has its own object, so an Int does not come back as a Float.
        for (type in listOf(BOOLEANS, INTS, FLOATS, TEXTS, SETS)) add(type, JsonObject())
        for ((key, value) in preferences) when (value) {
            is Boolean -> getAsJsonObject(BOOLEANS).addProperty(key, value)
            is Int -> getAsJsonObject(INTS).addProperty(key, value)
            is Float -> getAsJsonObject(FLOATS).addProperty(key, value)
            is String -> getAsJsonObject(TEXTS).addProperty(key, value)
            is Set<*> -> getAsJsonObject(SETS).add(key, JsonArray().apply { value.forEach { add(it.toString()) } })
        }
        add(SETTINGS, JsonObject().apply {
            for ((key, value) in settings) if (value == null) add(key, JsonNull.INSTANCE) else addProperty(key, value)
        })
    }.toString().toByteArray()

    companion object {
        private const val BOOLEANS = "booleans"
        private const val INTS = "ints"
        private const val FLOATS = "floats"
        private const val TEXTS = "texts"
        private const val SETS = "sets"
        private const val SETTINGS = "settings"

        fun decode(bytes: ByteArray): RestoreJournal {
            val root = JsonParser.parseString(String(bytes, Charsets.UTF_8)).asJsonObject
            fun each(type: String) = root.getAsJsonObject(type).entrySet()
            return RestoreJournal(buildMap {
                each(BOOLEANS).forEach { put(it.key, it.value.asBoolean) }
                each(INTS).forEach { put(it.key, it.value.asInt) }
                each(FLOATS).forEach { put(it.key, it.value.asFloat) }
                each(TEXTS).forEach { put(it.key, it.value.asString) }
                each(SETS).forEach { put(it.key, it.value.asJsonArray.map { item -> item.asString }.toSet()) }
            }, each(SETTINGS).associate { it.key to if (it.value.isJsonNull) null else it.value.asString })
        }
    }
}
