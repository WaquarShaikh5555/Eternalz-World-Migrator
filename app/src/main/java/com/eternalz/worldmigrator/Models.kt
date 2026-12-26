package com.eternalz.worldmigrator

import java.util.Locale

data class Player(
    val key: String,
    val label: String = "",
    val level: Long? = null,
    val xpProgress: Double? = null,
    val dimension: Long? = null,
    val position: List<Double> = emptyList(),
    val rotation: List<Double> = emptyList(),
    val uniqueId: Long? = null,
    val counts: Map<String, Int> = emptyMap(),
    val items: Map<String, List<String>> = emptyMap(),
    val used: Boolean = false,
    val pointers: List<String> = emptyList(),
) {
    val totalItems: Int get() = counts.values.sum()
    val displayKey: String get() = if (key == "~local_player") "Me · phone host" else key.removePrefix("player_server_")
    val xpText: String get() = "${level ?: 0} levels" + (xpProgress?.let { " · ${String.format(Locale.US, "%.1f", it * 100)}% to next" } ?: "")
    val positionText: String get() = if (position.size >= 3) position.take(3).joinToString(", ") { String.format(Locale.US, "%.2f", it) } else "Not recorded"
}

data class WorldInfo(val name: String?, val version: List<Long>, val players: List<Player>, val pointers: List<Pair<String, String>>) {
    val versionText: String get() = if (version.isEmpty()) "Unknown" else version.joinToString(".")
}

data class Discovery(val original: WorldInfo, val server: WorldInfo, val newPlayers: List<Player>, val recognized: List<String>, val message: String?)
data class Change(val field: String, val before: String, val after: String)
data class PlayerPlan(val source: Player, val target: Player, val result: Player, val copied: List<String>, val kept: List<String>, val dropped: List<String>, val serverOnly: List<String>, val changes: List<Change>)
data class Reference(val key: String, val changes: List<Change>)
data class Plan(val planId: String, val recordCount: Int, val players: List<PlayerPlan>, val references: List<Reference>, val warnings: List<String>)
data class Applied(val planId: String, val outputPath: String, val backupPath: String, val backupFiles: Int, val outputFiles: Int, val recordCount: Int, val outputSha256: String, val backupSha256: String, val verified: Boolean)
data class Restored(val outputPath: String, val outputFiles: Int, val outputSha256: String, val verified: Boolean)

class MigrationException(val code: String, message: String, val details: String? = null) : Exception(message)

internal fun Any?.map(): Map<*, *> = this as? Map<*, *> ?: emptyMap<Any, Any>()
internal fun Any?.list(): List<*> = this as? List<*> ?: emptyList<Any>()
internal fun Any?.text(): String = this as? String ?: ""
internal fun Any?.long(): Long? = (this as? Number)?.toLong()
internal fun Any?.int(): Int = (this as? Number)?.toInt() ?: 0
internal fun Any?.double(): Double? = (this as? Number)?.toDouble()
internal fun Any?.bool(): Boolean = this as? Boolean ?: false

internal fun parsePlayer(value: Any?): Player {
    val m = value.map()
    return Player(
        key = m["key"].text(), label = m["label"].text(), level = m["level"].long(),
        xpProgress = m["xp_progress"].double(), dimension = m["dimension"].long(),
        position = m["position"].list().mapNotNull { it.double() }, rotation = m["rotation"].list().mapNotNull { it.double() },
        uniqueId = m["unique_id"].long(), used = m["used"].bool(),
        counts = m["counts"].map().mapNotNull { (k, v) -> if (k is String) k to v.int() else null }.toMap(),
        items = m["items"].map().mapNotNull { (k, v) -> if (k is String) k to v.list().map { it.text() } else null }.toMap(),
        pointers = m["pointers"].list().map { it.text() },
    )
}

internal fun parseWorld(value: Any?): WorldInfo {
    val m = value.map()
    return WorldInfo(
        name = m["name"] as? String, version = m["version"].list().mapNotNull { it.long() },
        players = m["players"].list().map(::parsePlayer),
        pointers = m["pointers"].list().map { val p = it.map(); p["key"].text() to p["server_id"].text() },
    )
}

internal fun parseChanges(value: Any?): List<Change> = value.list().map {
    val m = it.map(); Change(m["field"].text(), m["before"].text(), m["after"].text())
}

internal fun parsePlan(value: Any?): Plan {
    val m = value.map()
    return Plan(
        planId = m["plan_id"].text(), recordCount = m["record_count"].int(),
        players = m["players"].list().map {
            val p = it.map()
            PlayerPlan(parsePlayer(p["source"]), parsePlayer(p["target"]), parsePlayer(p["result"]),
                p["copied"].list().map { x -> x.text() }, p["kept"].list().map { x -> x.text() },
                p["dropped"].list().map { x -> x.text() }, p["server_only"].list().map { x -> x.text() }, parseChanges(p["changes"]))
        },
        references = m["references"].list().map { val r = it.map(); Reference(r["key"].text(), parseChanges(r["changes"])) },
        warnings = m["warnings"].list().map { it.text() },
    )
}
