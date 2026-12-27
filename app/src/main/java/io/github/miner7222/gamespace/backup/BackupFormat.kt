// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace.backup

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/** Why a file was refused. */
class BackupException(val reason: Reason, message: String) : Exception(message) {
    enum class Reason { DAMAGED, NEWER, FAILED }
}

/** The screen size in pixels the overlay positions belong to; they mean nothing on another one. */
data class BackupScreen(val shortSide: Int, val longSide: Int)

/**
 * [preferences] hold Boolean, Int, Float, String and Set<String> values, [settings] the raw text of
 * the settings provider. A key that is missing stands for the default.
 */
data class BackupValues(
    val preferences: Map<String, Any>,
    val settings: Map<String, String>,
    val screen: BackupScreen?,
)

/**
 * The values a key may have. [check] returns the value to keep, or null for none. It calls the
 * given function for everything that is not legal: writing a backup leaves such a part out, as the
 * app does when it reads it, while a file that has one is refused.
 */
class PreferenceRule(internal val check: (JsonElement, (String) -> Unit) -> Any?)
class SettingRule(internal val check: (String, (String) -> Unit) -> String?)

object BackupRules {
    private val packageName = Regex("[a-zA-Z0-9_.]{1,255}")
    private val identifier = Regex("[a-zA-Z0-9_]{1,64}")

    fun flag() = PreferenceRule { value, bad ->
        value.primitive()?.takeIf { it.isBoolean }?.asBoolean.also { if (it == null) bad("not a boolean") }
    }

    fun int(accepts: (Int) -> Boolean) = PreferenceRule { value, bad ->
        value.primitive()?.takeIf { it.isNumber }?.asString?.toIntOrNull()?.takeIf(accepts)
            .also { if (it == null) bad("not an allowed number") }
    }

    fun float(range: ClosedFloatingPointRange<Float>) = PreferenceRule { value, bad ->
        value.primitive()?.takeIf { it.isNumber }?.asString?.toFloatOrNull()?.takeIf { it in range }
            .also { if (it == null) bad("not an allowed number") }
    }

    /** A number that is stored as text. */
    fun intText(accepts: (Int) -> Boolean) = text { it.toIntOrNull()?.let(accepts) == true }

    fun text(accepts: (String) -> Boolean) = PreferenceRule { value, bad ->
        value.primitive()?.takeIf { it.isString }?.asString?.takeIf(accepts)
            .also { if (it == null) bad("not an allowed text") }
    }

    fun identifiers() = list { identifier.matches(it) }

    fun packages() = list { packageName.matches(it) }

    /** A comma separated list; an empty one is a choice of its own. */
    fun list(accepts: (String) -> Boolean) = PreferenceRule { value, bad ->
        val text = value.primitive()?.takeIf { it.isString }?.asString
        if (text == null) bad("not a list")
        text?.split(',')?.filter { it.isNotEmpty() }?.filter { item ->
            accepts(item).also { if (!it) bad("unexpected list entry") }
        }?.joinToString(",")
    }

    fun packageSet() = PreferenceRule { value, bad ->
        if (value !is JsonArray) bad("not a list")
        (value as? JsonArray)?.mapNotNull { item ->
            item.primitive()?.takeIf { it.isString }?.asString?.takeIf(packageName::matches)
                .also { if (it == null) bad("unexpected list entry") }
        }?.toSet()
    }

    fun number(accepts: (Int) -> Boolean) = SettingRule { raw, bad ->
        raw.toIntOrNull()?.takeIf(accepts)?.toString().also { if (it == null) bad("not an allowed number") }
    }

    fun packageList(separator: Char) = SettingRule { raw, bad ->
        raw.split(separator).map { it.trim() }.filter { it.isNotEmpty() }.filter { item ->
            packageName.matches(item).also { if (!it) bad("unexpected package") }
        }.distinct().joinToString(separator.toString())
    }

    /** `package=mode;package=mode`; an entry without a mode is an old one and means Balanced. */
    fun games() = SettingRule { raw, bad ->
        raw.split(';').filter { it.isNotEmpty() }.mapNotNull { entry ->
            val name = entry.substringBefore('=')
            val mode = if ('=' in entry) entry.substringAfter('=').toIntOrNull() else 1
            if (packageName.matches(name) && mode in 0..3) name to mode else {
                bad("unexpected game")
                null
            }
        }.distinctBy { it.first }.joinToString(";") { "${it.first}=${it.second}" }
    }

    /** An object of games with one number each. */
    fun gameNumbers(accepts: (Int) -> Boolean) = perGame { value, bad ->
        value.int()?.takeIf(accepts)?.let(::JsonPrimitive).also { if (it == null) bad("not an allowed number") }
    }

    fun gameTexts(accepts: (String) -> Boolean) = perGame { value, bad ->
        value.primitive()?.takeIf { it.isString && accepts(it.asString) }
            .also { if (it == null) bad("not an allowed text") }
    }

    /** An object of games with an object of numbers each. Options this version lacks are ignored. */
    fun gameOptions(accepts: Map<String, (Int) -> Boolean>) = perGame { value, bad ->
        if (value !is JsonObject) bad("not an object")
        (value as? JsonObject)?.let { game ->
            JsonObject().apply {
                for ((key, item) in game.entrySet()) {
                    val rule = accepts[key] ?: continue
                    val number = item.int()?.takeIf(rule)
                    if (number == null) bad("not an allowed number") else addProperty(key, number)
                }
            }.takeIf { it.size() > 0 }
        }
    }

    private fun perGame(check: (JsonElement, (String) -> Unit) -> JsonElement?) = SettingRule { raw, bad ->
        val map = try {
            JsonParser.parseString(raw) as? JsonObject
        } catch (_: JsonParseException) {
            null
        }
        if (map == null) bad("not an object")
        map?.let { games ->
            JsonObject().apply {
                for ((name, value) in games.entrySet()) {
                    if (!packageName.matches(name)) bad("unexpected package")
                    else check(value, bad)?.let { add(name, it) }
                }
            }.toString()
        }
    }

    private fun JsonElement.primitive() = this as? JsonPrimitive
    private fun JsonElement.int() = primitive()?.takeIf { it.isNumber }?.asString?.toIntOrNull()
}

/** One JSON object with a format name and a version; values are checked on both ways. */
class BackupFormat(
    private val preferenceRules: Map<String, PreferenceRule>,
    private val settingRules: Map<String, SettingRule>,
) {
    /** [values] with everything left out that the app itself would not accept. */
    fun clean(values: BackupValues): BackupValues = BackupValues(
        checkPreferences(values.preferences.mapValues { toJson(it.value) }) {},
        checkSettings(values.settings) {},
        values.screen,
    )

    fun encode(values: BackupValues): ByteArray {
        val clean = clean(values)
        return JsonObject().apply {
            addProperty(FORMAT, NAME)
            addProperty(VERSION, CURRENT)
            clean.screen?.let {
                add(SCREEN, JsonObject().apply {
                    addProperty("short", it.shortSide)
                    addProperty("long", it.longSide)
                })
            }
            add(PREFERENCES, JsonObject().apply {
                clean.preferences.toSortedMap().forEach { (key, value) -> add(key, toJson(value)) }
            })
            add(SETTINGS, JsonObject().apply {
                clean.settings.toSortedMap().forEach { (key, value) -> addProperty(key, value) }
            })
        }.toString().toByteArray()
    }

    /** Checks the whole file; nothing of a file with an illegal value is used. */
    fun decode(bytes: ByteArray): BackupValues {
        try {
            val root = JsonParser.parseString(String(bytes, Charsets.UTF_8)) as? JsonObject
                ?: throw damaged("not an object")
            if ((root[FORMAT] as? JsonPrimitive)?.asString != NAME) throw damaged("not a Game Space backup")
            val version = (root[VERSION] as? JsonPrimitive)?.takeIf { it.isNumber }?.asString?.toIntOrNull()
                ?.takeIf { it > 0 } ?: throw damaged("no version")
            if (version > CURRENT) {
                throw BackupException(BackupException.Reason.NEWER, "Backup version $version is newer than $CURRENT")
            }
            val preferences = section(root, PREFERENCES).entrySet().associate { it.key to it.value }
            val settings = section(root, SETTINGS).entrySet().filter { it.key in settingRules }.associate {
                it.key to ((it.value as? JsonPrimitive)?.takeIf { text -> text.isString }?.asString
                    ?: throw damaged("${it.key}: not a text"))
            }
            return BackupValues(
                checkPreferences(preferences) { throw damaged(it) },
                checkSettings(settings) { throw damaged(it) },
                screen(root),
            )
        } catch (e: BackupException) {
            throw e
        } catch (e: RuntimeException) {
            throw damaged(e.javaClass.simpleName)
        } catch (_: StackOverflowError) {
            throw damaged("nested too deeply")
        }
    }

    private fun section(root: JsonObject, name: String): JsonObject =
        root[name] as? JsonObject ?: throw damaged("$name missing")

    private fun screen(root: JsonObject): BackupScreen? {
        val screen = root[SCREEN] ?: return null
        fun side(name: String) = ((screen as? JsonObject)?.get(name) as? JsonPrimitive)
            ?.takeIf { it.isNumber }?.asString?.toIntOrNull()?.takeIf { it > 0 }
            ?: throw damaged("$SCREEN: $name")
        return BackupScreen(side("short"), side("long"))
    }

    private fun checkPreferences(values: Map<String, JsonElement>, bad: (String) -> Unit): Map<String, Any> =
        buildMap {
            for ((key, value) in values) {
                val rule = preferenceRules[key] ?: continue
                rule.check(value) { bad("$key: $it") }?.let { put(key, it) }
            }
        }

    private fun checkSettings(values: Map<String, String>, bad: (String) -> Unit): Map<String, String> =
        buildMap {
            for ((key, value) in values) {
                val rule = settingRules[key] ?: continue
                rule.check(value) { bad("$key: $it") }?.let { put(key, it) }
            }
        }

    private fun toJson(value: Any): JsonElement = when (value) {
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Set<*> -> JsonArray().apply { value.map { it.toString() }.sorted().forEach(::add) }
        else -> JsonArray()
    }

    private fun damaged(message: String) = BackupException(BackupException.Reason.DAMAGED, message)

    companion object {
        const val CURRENT = 1
        private const val NAME = "io.chaldeaprjkt.gamespace.settings"
        private const val FORMAT = "format"
        private const val VERSION = "version"
        private const val SCREEN = "screen"
        private const val PREFERENCES = "preferences"
        private const val SETTINGS = "settings"
    }
}
