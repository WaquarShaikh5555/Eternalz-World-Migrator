package com.eternalz.worldmigrator

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Starts Chaquopy exactly once and preloads the native LevelDB library. */
object McPython {
    fun init(context: Context) {
        // Loading the .so here too means Python's ctypes.CDLL("libmcleveldb.so")
        // finds an already-registered library in the app's linker namespace.
        try {
            System.loadLibrary("mcleveldb")
        } catch (_: Throwable) {
            // If this fails, ping() below will report it clearly.
        }
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(context.applicationContext))
        }
    }
}

class McException(
    val code: String,
    message: String,
    val backupName: String? = null,
) : Exception(message)

/** One player's inventory/XP/position snapshot (from a decoded record). */
data class Summary(
    val level: Int?,
    val progress: Double?,
    val dimension: Int?,
    val pos: List<Double>,
    val uniqueId: Long?,
    val inventory: List<String>,
    val armor: List<String>,
    val offhand: List<String>,
    val enderChest: List<String>,
) {
    val itemsTotal: Int get() = inventory.size + armor.size + offhand.size + enderChest.size

    fun posText(): String =
        if (pos.isEmpty()) "unknown"
        else pos.joinToString(", ") { String.format(Locale.US, "%.1f", it) }

    fun countsText(): String =
        "$itemsTotal stacks (inventory ${inventory.size}, armour ${armor.size}, " +
            "offhand ${offhand.size}, ender chest ${enderChest.size})"
}

data class PlayerRecord(
    val key: String,
    val kind: String, // "local" (~local_player) or "server" (player_server_<uuid>)
    val summary: Summary,
    val pointers: List<String>,
    val name: String? = null, // gamertag when the world files carry one
    val isNew: Boolean = false,
) {
    val level: Int? get() = summary.level
}

data class WorldInfo(
    val version: List<Int>,
    val records: List<PlayerRecord>,
    val pointerCount: Int,
)

data class CompareInfo(
    val beforeVersion: List<Int>,
    val afterVersion: List<Int>,
    val beforeRecords: List<PlayerRecord>,
    val afterRecords: List<PlayerRecord>,
    val newKeys: Set<String>,
    val worldsEqual: Boolean,
    // Automatic matching decided by the engine: (original key -> server key)
    // pairs to migrate, server keys that may be overwritten because the
    // server copy is an empty shell, and records already correct as-is.
    val autoMappings: List<Pair<String, String>>,
    val autoOverwrite: List<String>,
    val alreadyDone: Set<String>,
    val unmatchedNew: Int,
    val unmatchedSources: Int,
)

data class PlanPair(
    val sourceKey: String,
    val targetKey: String,
    val sourceName: String? = null,
    val targetName: String? = null,
    val source: Summary,
    val targetNow: Summary,
    val result: Summary,
    val copiedTags: List<String>,
    val keptTags: List<String>,
    val droppedTags: List<String>,
    val serverOnlyTags: List<String>,
    val warnings: List<String>,
)

data class PlanInfo(
    val planId: String,
    val putsCount: Int,
    val pairs: List<PlanPair>,
    val ownerChangedRecords: Int,
    val ownerRecords: List<String>,
    val warnings: List<String>,
    val details: String,
)

data class ApplyResult(
    val planId: String,
    val putsCount: Int,
    val backupPath: String?,
    val backupName: String?,
    val outputPath: String,
)

data class RestoreResult(
    val outputPath: String,
    val backupName: String,
    val worldVersion: List<Int>,
)

/**
 * Calls the Python wrapper in mcwire.py. Python always answers with JSON;
 * failures become [McException] carrying a machine code + the tool's own
 * (already plain-language) message. Nothing here parses printed text.
 */
object McBridge {

    private fun call(attr: String, vararg args: Any): JSONObject {
        val raw = Python.getInstance().getModule("mcwire").callAttr(attr, *args).toString()
        val jo = JSONObject(raw)
        if (!jo.optBoolean("ok")) {
            val backupName = if (jo.isNull("backupName")) null
            else jo.optString("backupName").ifEmpty { null }
            throw McException(
                code = jo.optString("code", "ERROR"),
                message = jo.optString("message", "Unknown error"),
                backupName = backupName,
            )
        }
        return jo
    }

    suspend fun ping(): String = withContext(Dispatchers.IO) {
        call("ping").optString("python")
    }

    suspend fun inspect(path: String, scratchDir: String): WorldInfo =
        withContext(Dispatchers.IO) {
            val jo = call("inspect_world", path, scratchDir)
            WorldInfo(
                version = jo.intList("worldVersion"),
                records = jo.recordList("records"),
                pointerCount = jo.optInt("pointerCount"),
            )
        }

    suspend fun findNewPlayers(
        beforePath: String,
        afterPath: String,
        scratchDir: String,
    ): CompareInfo = withContext(Dispatchers.IO) {
        val jo = call("find_new_players", beforePath, afterPath, scratchDir)
        val newKeys = jo.stringList("newKeys").toSet()
        fun mark(records: List<PlayerRecord>) =
            records.map { if (it.key in newKeys) it.copy(isNew = true) else it }
        val auto = mutableListOf<Pair<String, String>>()
        val autoArr = jo.optJSONArray("autoMappings") ?: JSONArray()
        for (i in 0 until autoArr.length()) {
            val pair = autoArr.optJSONArray(i) ?: continue
            if (pair.length() == 2) auto += pair.optString(0) to pair.optString(1)
        }
        CompareInfo(
            beforeVersion = jo.intList("beforeVersion"),
            afterVersion = jo.intList("afterVersion"),
            beforeRecords = mark(jo.recordList("beforeRecords")),
            afterRecords = mark(jo.recordList("afterRecords")),
            newKeys = newKeys,
            worldsEqual = jo.optBoolean("worldsEqual"),
            autoMappings = auto,
            autoOverwrite = jo.stringList("autoOverwrite"),
            alreadyDone = jo.stringList("alreadyDone").toSet(),
            unmatchedNew = jo.optInt("unmatchedNew"),
            unmatchedSources = jo.optInt("unmatchedSources"),
        )
    }

    suspend fun buildPreview(
        sourcePath: String,
        targetPath: String,
        payloadJson: String,
        scratchDir: String,
    ): PlanInfo = withContext(Dispatchers.IO) {
        val jo = call("build_preview", sourcePath, targetPath, payloadJson, scratchDir)
        val pairs = mutableListOf<PlanPair>()
        val arr = jo.optJSONArray("pairs") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            pairs += PlanPair(
                sourceKey = p.getString("sourceKey"),
                targetKey = p.getString("targetKey"),
                sourceName = p.optStringOrNull("sourceName"),
                targetName = p.optStringOrNull("targetName"),
                source = p.getJSONObject("source").toSummary(),
                targetNow = p.getJSONObject("targetNow").toSummary(),
                result = p.getJSONObject("result").toSummary(),
                copiedTags = p.stringList("copiedTags"),
                keptTags = p.stringList("keptTags"),
                droppedTags = p.stringList("droppedTags"),
                serverOnlyTags = p.stringList("serverOnlyTags"),
                warnings = p.stringList("warnings"),
            )
        }
        PlanInfo(
            planId = jo.getString("planId"),
            putsCount = jo.optInt("putsCount"),
            pairs = pairs,
            ownerChangedRecords = jo.optInt("ownerChangedRecords"),
            ownerRecords = jo.stringList("ownerRecords"),
            warnings = jo.stringList("warnings"),
            details = jo.optString("details"),
        )
    }

    suspend fun applyMigration(
        sourcePath: String,
        serverZipPath: String,
        workDir: String,
        backupDir: String,
        payloadJson: String,
        scratchDir: String,
    ): ApplyResult = withContext(Dispatchers.IO) {
        val jo = call(
            "apply_migration", sourcePath, serverZipPath, workDir,
            backupDir, payloadJson, scratchDir,
        )
        ApplyResult(
            planId = jo.getString("planId"),
            putsCount = jo.optInt("putsCount"),
            backupPath = if (jo.isNull("backupPath")) null else jo.optString("backupPath"),
            backupName = if (jo.isNull("backupName")) null else jo.optString("backupName"),
            outputPath = jo.getString("outputPath"),
        )
    }

    suspend fun restoreBackup(backupPath: String, workDir: String): RestoreResult =
        withContext(Dispatchers.IO) {
            val jo = call("restore_backup", backupPath, workDir)
            RestoreResult(
                outputPath = jo.getString("outputPath"),
                backupName = jo.optString("backupName"),
                worldVersion = jo.intList("worldVersion"),
            )
        }

    fun mappingsPayload(
        mappings: List<Pair<String, String>>,
        allowOverwrite: List<String>,
        allowVersionMismatch: Boolean,
        confirmPlanId: String? = null,
    ): String {
        val arr = JSONArray()
        for ((src, dst) in mappings) {
            arr.put(JSONArray().put(src).put(dst))
        }
        val jo = JSONObject()
        jo.put("mappings", arr)
        jo.put("allow_overwrite", JSONArray(allowOverwrite))
        jo.put("allow_version_mismatch", allowVersionMismatch)
        if (confirmPlanId != null) jo.put("confirm_plan_id", confirmPlanId)
        return jo.toString()
    }
}

// ----------------------------------------------------------------- JSON utils
private fun JSONObject.optStringOrNull(name: String): String? =
    if (isNull(name)) null else optString(name).ifEmpty { null }

private fun JSONObject.stringList(name: String): List<String> {
    val arr = optJSONArray(name) ?: return emptyList()
    return List(arr.length()) { arr.optString(it) }
}

private fun JSONObject.intList(name: String): List<Int> {
    val arr = optJSONArray(name) ?: return emptyList()
    return List(arr.length()) { arr.optInt(it) }
}

private fun JSONObject.doubleList(name: String): List<Double> {
    val arr = optJSONArray(name) ?: return emptyList()
    return List(arr.length()) { arr.optDouble(it) }
}

private fun JSONObject.toSummary(): Summary = Summary(
    level = if (isNull("level")) null else getInt("level"),
    progress = if (isNull("progress")) null else getDouble("progress"),
    dimension = if (isNull("dimension")) null else getInt("dimension"),
    pos = doubleList("pos").filter { !it.isNaN() },
    uniqueId = if (isNull("uniqueId")) null else getLong("uniqueId"),
    inventory = stringList("inventory"),
    armor = stringList("armor"),
    offhand = stringList("offhand"),
    enderChest = stringList("enderChest"),
)

private fun JSONObject.recordList(name: String): List<PlayerRecord> {
    val arr = optJSONArray(name) ?: return emptyList()
    return List(arr.length()) { i ->
        val r = arr.getJSONObject(i)
        PlayerRecord(
            key = r.getString("key"),
            kind = r.optString("kind"),
            summary = r.toSummary(),
            pointers = r.stringList("pointers"),
            name = r.optStringOrNull("name"),
        )
    }
}

// ------------------------------------------------------- plain-language errors
/** Maps the engine's message to a calm headline + explanation for the UI. */
fun friendlyError(e: McException): Pair<String, String> {
    val msg = e.message ?: "Unknown error"
    return when {
        msg.contains("already has items") ->
            "That server record already has items or XP" to
                "This usually means something was picked up after joining the server. " +
                "If you are certain this record belongs to the player you picked, you can " +
                "allow overwriting it — but only then, because its current items will be replaced. " +
                "(${msg.substringBefore("\n").trim()})"
        msg.contains("Stop the server") || msg.contains("in use") ->
            "The server world is still open" to
                "Stop the Bedrock server completely, then download the world again and retry. " +
                "A running server keeps the world locked so it can be written safely."
        msg.contains("no Bedrock world") ->
            "This is not a complete Bedrock world" to
                "Choose an export containing level.dat and db/CURRENT. The app copies " +
                "the picked file and looks inside it; this is what it reported: " +
                "(${msg.trim()})"
        e.code == "BAD_ZIP" ->
            "That file is not a readable .mcworld" to
                "The file appears to be damaged or is not a zip archive. Export/download " +
                "the world again and pick the fresh file. Nothing was changed."
        msg.contains("older than") ->
            "The server world is older than your phone world" to
                "Update the Bedrock Dedicated Server to the same or a newer version, " +
                "then re-copy the world. (${msg.trim()})"
        msg.contains("cannot read the world version") ->
            "Could not read the world version" to
                "One of the files may be damaged or from an unsupported edition. " +
                "Re-export both worlds and try again. (${msg.trim()})"
        msg.contains("another player in the original world") ->
            "That would overwrite a different player" to
                "The record you picked on the server is actually another player's own " +
                "original record, so the tool refuses to touch it. Pick the NEW record " +
                "the server created for this player instead."
        msg.contains("byte-exactly") || e.code == "NBT" ->
            "A player record uses a newer/unknown format" to
                "The migration engine could not safely read one record, so it stopped " +
                "without changing anything. Updating Minecraft and the server to the " +
                "same version usually fixes this. (${msg.trim()})"
        e.code == "NATIVE" ->
            "Internal library problem" to
                "The app's bundled Minecraft LevelDB library failed to load on this " +
                "device. Please report this with your phone model. (${msg.trim()})"
        e.code == "NOT_FOUND" ->
            "File not found" to
                "The picked file could not be read. Please pick it again. (${msg.trim()})"
        else ->
            "Something went wrong" to msg
    }
}

fun versionText(version: List<Int>): String =
    if (version.isEmpty()) "unknown" else version.joinToString(".")
