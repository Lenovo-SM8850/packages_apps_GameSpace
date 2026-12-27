// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace

import io.github.miner7222.gamespace.backup.BackupException
import io.github.miner7222.gamespace.backup.BackupFormat
import io.github.miner7222.gamespace.backup.BackupRules
import io.github.miner7222.gamespace.backup.BackupScreen
import io.github.miner7222.gamespace.backup.BackupValues
import io.github.miner7222.gamespace.backup.RestoreJournal

private val format = BackupFormat(
    mapOf(
        "flag" to BackupRules.flag(),
        "int" to BackupRules.int { it in 0..100 },
        "color" to BackupRules.int { true },
        "float" to BackupRules.float(0f..1f),
        "mode" to BackupRules.intText { it in 0..2 },
        "tiles" to BackupRules.identifiers(),
        "apps" to BackupRules.packages(),
        "games" to BackupRules.packageSet(),
    ),
    mapOf(
        "list" to BackupRules.games(),
        "denied" to BackupRules.packageList(';'),
        "sort" to BackupRules.number { it in 0..1 },
        "options" to BackupRules.gameOptions(mapOf("calls" to { it in 0..2 })),
        "ratios" to BackupRules.gameTexts { it == "1:1.8" },
        "factor" to BackupRules.gameNumbers { it in 0..2 },
    ),
)

private fun refused(text: String, reason: BackupException.Reason = BackupException.Reason.DAMAGED) {
    val error = try {
        format.decode(text.toByteArray())
        null
    } catch (e: BackupException) {
        e
    }
    check(error?.reason == reason) { "$text: ${error?.reason}" }
}

private fun file(preferences: String = "{}", settings: String = "{}", version: String = "1", extra: String = "") =
    """{"format":"io.chaldeaprjkt.gamespace.settings","version":$version,$extra"preferences":$preferences,"settings":$settings}"""

/** Standalone JVM checks of the backup file and the restore journal. */
fun main() {
    val values = BackupValues(
        mapOf("flag" to false, "int" to 40, "color" to 0xFF00FF00.toInt(), "float" to 0.35f, "mode" to "2",
            "tiles" to "wifi,crosshair", "apps" to "", "games" to setOf("b.game", "a.game")),
        mapOf("list" to "a.game=2;b.game=0", "denied" to "c.game", "sort" to "1",
            "options" to """{"a.game":{"calls":2}}""", "ratios" to """{"a.game":"1:1.8"}""",
            "factor" to """{"a.game":1}"""),
        BackupScreen(1600, 2560))
    check(format.decode(format.encode(values)) == values)

    // Nothing set stays nothing set.
    val empty = BackupValues(emptyMap(), emptyMap(), null)
    check(format.decode(format.encode(empty)) == empty)

    // What the app would not accept is left out of a new file.
    val messy = format.decode(format.encode(BackupValues(
        mapOf("int" to 400, "flag" to "text", "mode" to "9", "tiles" to "wifi,,b d", "unknown" to 1),
        mapOf("list" to "a.game;b.game=7;;c.game=x;d.game=3;d.game=1", "sort" to "x", "options" to "broken",
            "factor" to """{"a.game":5,"b.game":2,"bad name":1}"""), null)))
    check(messy.preferences == mapOf<String, Any>("tiles" to "wifi")) { messy }
    check(messy.settings == mapOf("list" to "a.game=1;d.game=3", "factor" to """{"b.game":2}""")) { messy }

    // Unknown keys and options are ignored.
    val newer = format.decode(file("""{"flag":true,"later":[1]}""",
        """{"options":"{\"a.game\":{\"calls\":1,\"later\":\"x\"}}","later":5}""", extra = "\"more\":1,").toByteArray())
    check(newer.preferences == mapOf<String, Any>("flag" to true))
    check(newer.settings == mapOf("options" to """{"a.game":{"calls":1}}"""))

    // A newer version is told apart from a damaged file, whatever else it holds.
    refused(file("[]", version = "2"), BackupException.Reason.NEWER)
    refused("")
    refused("PK\u0003\u0004")
    refused("[]")
    refused("{}")
    refused("""{"format":[1,2],"version":1}""")
    refused(file(version = "0"))
    refused(file(version = "\"1\""))
    refused(file(version = "1.5"))
    refused(file().dropLast(20))
    refused(file().replace("settings\":{}", "other\":{}"))
    refused("[".repeat(200_000))

    // One illegal value refuses the whole file.
    refused(file("""{"flag":"true"}"""))
    refused(file("""{"flag":null}"""))
    refused(file("""{"int":101}"""))
    refused(file("""{"int":1.5}"""))
    refused(file("""{"color":99999999999}"""))
    refused(file("""{"float":2}"""))
    refused(file("""{"float":"NaN"}"""))
    refused(file("""{"mode":2}"""))
    refused(file("""{"tiles":"wifi,b d"}"""))
    refused(file("""{"games":"a.game"}"""))
    refused(file("""{"games":["a;b=1"]}"""))
    refused(file(settings = """{"sort":1}"""))
    refused(file(settings = """{"sort":"2"}"""))
    refused(file(settings = """{"list":"a.game=4"}"""))
    refused(file(settings = """{"denied":"a b"}"""))
    refused(file(settings = """{"options":"[]"}"""))
    refused(file(settings = """{"options":"{\"a.game\":{\"calls\":3}}"}"""))
    refused(file(settings = """{"factor":"{\"a.game\":\"1\"}"}"""))
    refused(file(extra = "\"screen\":{\"short\":0,\"long\":5},"))

    // The journal keeps types and missing settings.
    val journal = RestoreJournal(mapOf("a" to true, "b" to 1, "c" to 1f, "d" to "1", "e" to setOf("x", "y"), "f" to emptySet<String>()),
        mapOf("set" to "", "missing" to null))
    val read = RestoreJournal.decode(journal.encode())
    check(read == journal && read.preferences["c"] is Float && "missing" in read.settings)
    println("BACKUP_FORMAT_OK")
}
