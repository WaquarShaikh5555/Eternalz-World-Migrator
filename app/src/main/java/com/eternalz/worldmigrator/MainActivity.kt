package com.eternalz.worldmigrator

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        McPython.init(this)
        setContent {
            MaterialTheme {
                MigratorApp()
            }
        }
    }
}

private enum class Step { START, INSTRUCTIONS, MATCH, PREVIEW, DONE }

private fun displayName(context: Context, uri: Uri): String {
    var name: String? = null
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) name = cursor.getString(idx)
    }
    return name ?: uri.lastPathSegment ?: "picked-file"
}

/** Copies a picked file into app storage. The picked file itself is never modified. */
private fun copyUriToFile(context: Context, uri: Uri, dest: File) {
    dest.parentFile?.mkdirs()
    val input = context.contentResolver.openInputStream(uri)
        ?: throw IOException("Could not read the picked file")
    input.use { from -> dest.outputStream().use { to -> from.copyTo(to) } }
}

private fun labelFor(key: String): String =
    if (key == "~local_player") "Me (host on the phone world)"
    else "player_server_" + key.removePrefix("player_server_").take(13) + "…"

private fun fmt(d: Double?): String =
    d?.let { String.format(Locale.US, "%.2f", it) } ?: "?"

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
}

@Composable
private fun InfoCard(text: String) {
    Card(Modifier.fillMaxWidth()) {
        Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun RadioRow(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled) { onClick() },
    ) {
        RadioButton(selected = selected, onClick = onClick, enabled = enabled)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ItemBlock(title: String, items: List<String>) {
    if (items.isEmpty()) {
        Text("$title: empty", style = MaterialTheme.typography.bodyMedium)
    } else {
        Text("$title (${items.size}):", fontWeight = FontWeight.SemiBold)
        Text(items.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun MigratorApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var step by remember { mutableStateOf(Step.START) }
    var busy by remember { mutableStateOf<String?>(null) }
    var errorDialog by remember { mutableStateOf<Pair<String, String>?>(null) }
    var sessionDir by remember { mutableStateOf<File?>(null) }
    var originalPath by remember { mutableStateOf<String?>(null) }
    var originalName by remember { mutableStateOf<String?>(null) }
    var originalInfo by remember { mutableStateOf<WorldInfo?>(null) }
    var serverPath by remember { mutableStateOf<String?>(null) }
    var serverName by remember { mutableStateOf<String?>(null) }
    var compare by remember { mutableStateOf<CompareInfo?>(null) }
    val mappings = remember { mutableStateMapOf<String, String>() }
    var joinedDone by remember { mutableStateOf(false) }
    var allowOverwrite by remember { mutableStateOf(false) }
    var allowVersionMismatch by remember { mutableStateOf(false) }
    var plan by remember { mutableStateOf<PlanInfo?>(null) }
    var offerOverwrite by remember { mutableStateOf(false) }
    var showApplyConfirm by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }
    var applyResult by remember { mutableStateOf<ApplyResult?>(null) }
    var doneOutputPath by remember { mutableStateOf<String?>(null) }
    var doneIsRestore by remember { mutableStateOf(false) }
    var doneBackupName by remember { mutableStateOf<String?>(null) }
    var savedFlag by remember { mutableStateOf(false) }
    var internalBackups by remember { mutableStateOf<List<File>>(emptyList()) }

    fun ensureSession(): File {
        sessionDir?.let { return it }
        val dir = File(context.filesDir, "work/${System.currentTimeMillis()}")
        dir.mkdirs()
        sessionDir = dir
        return dir
    }

    fun scratchDirPath(): String = File(ensureSession(), "scratch").path

    fun backupDirPath(): String = File(context.filesDir, "backups").path

    fun fail(e: McException) {
        if (e.message?.contains("already has items") == true) {
            offerOverwrite = true
        } else {
            errorDialog = friendlyError(e)
        }
        e.backupName?.let { doneBackupName = it }
    }

    fun failAny(e: Exception) {
        if (e is McException) fail(e)
        else errorDialog = "Something went wrong" to (e.message ?: "Unknown error")
    }

    fun doRestore(backupPath: String, displayName: String) {
        scope.launch {
            busy = "Restoring the backup…"
            try {
                val work = File(context.filesDir, "work/restore-${System.currentTimeMillis()}")
                val res = McBridge.restoreBackup(backupPath, work.path)
                doneOutputPath = res.outputPath
                doneIsRestore = true
                doneBackupName = displayName
                savedFlag = false
                applyResult = null
                step = Step.DONE
            } catch (e: Exception) {
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    fun selectedPairs(): List<Pair<String, String>> =
        mappings.entries.filter { it.value.isNotEmpty() }.map { it.value to it.key }

    fun runPreview() {
        val src = originalPath ?: return
        val tgt = serverPath ?: return
        val pairs = selectedPairs()
        scope.launch {
            busy = "Building the preview (dry run — nothing is changed yet)…"
            try {
                val payload = McBridge.mappingsPayload(
                    mappings = pairs,
                    allowOverwrite = if (allowOverwrite) pairs.map { it.second } else emptyList(),
                    allowVersionMismatch = allowVersionMismatch,
                )
                plan = McBridge.buildPreview(src, tgt, payload, scratchDirPath())
                step = Step.PREVIEW
            } catch (e: Exception) {
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    fun runApply() {
        val p = plan ?: return
        val src = originalPath ?: return
        val tgt = serverPath ?: return
        val pairs = selectedPairs()
        scope.launch {
            busy = "Backing up the server world, then applying… big worlds can take a minute."
            try {
                val payload = McBridge.mappingsPayload(
                    mappings = pairs,
                    allowOverwrite = if (allowOverwrite) pairs.map { it.second } else emptyList(),
                    allowVersionMismatch = allowVersionMismatch,
                    confirmPlanId = p.planId,
                )
                val res = McBridge.applyMigration(
                    sourcePath = src,
                    serverZipPath = tgt,
                    workDir = File(ensureSession(), "out").path,
                    backupDir = backupDirPath(),
                    payloadJson = payload,
                    scratchDir = scratchDirPath(),
                )
                applyResult = res
                doneOutputPath = res.outputPath
                doneIsRestore = false
                doneBackupName = res.backupName
                savedFlag = false
                showApplyConfirm = false
                step = Step.DONE
            } catch (e: Exception) {
                showApplyConfirm = false
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    fun startOver() {
        val old = sessionDir
        step = Step.START
        originalPath = null
        originalName = null
        originalInfo = null
        serverPath = null
        serverName = null
        compare = null
        mappings.clear()
        joinedDone = false
        allowOverwrite = false
        allowVersionMismatch = false
        plan = null
        applyResult = null
        doneOutputPath = null
        doneIsRestore = false
        doneBackupName = null
        savedFlag = false
        sessionDir = null
        if (old != null) {
            scope.launch { withContext(Dispatchers.IO) { old.deleteRecursively() } }
        }
    }

    val pickOriginal = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "Reading your original world…"
            try {
                val name = withContext(Dispatchers.IO) { displayName(context, uri) }
                if (!name.endsWith(".mcworld", true) && !name.endsWith(".zip", true)) {
                    errorDialog = "That doesn't look like a .mcworld file" to
                        "You picked “$name”. Please choose the world file exported from " +
                        "Minecraft — it ends in .mcworld."
                } else {
                    val dest = File(ensureSession(), "original.mcworld")
                    withContext(Dispatchers.IO) { copyUriToFile(context, uri, dest) }
                    originalPath = dest.path
                    originalName = name
                    originalInfo = McBridge.inspect(dest.path, scratchDirPath())
                    step = Step.INSTRUCTIONS
                }
            } catch (e: Exception) {
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    val pickServer = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val src = originalPath ?: return@rememberLauncherForActivityResult
        scope.launch {
            busy = "Comparing the server world with your original…"
            try {
                val name = withContext(Dispatchers.IO) { displayName(context, uri) }
                if (!name.endsWith(".mcworld", true) && !name.endsWith(".zip", true)) {
                    errorDialog = "That doesn't look like a .mcworld file" to
                        "You picked “$name”. Please choose the world file downloaded " +
                        "from the server — it ends in .mcworld."
                } else {
                    val dest = File(ensureSession(), "server.mcworld")
                    withContext(Dispatchers.IO) { copyUriToFile(context, uri, dest) }
                    val cmp = McBridge.findNewPlayers(src, dest.path, scratchDirPath())
                    serverPath = dest.path
                    serverName = name
                    compare = cmp
                    mappings.clear()
                    cmp.afterRecords.filter { it.kind == "server" }
                        .forEach { mappings[it.key] = "" }
                    plan = null
                    step = Step.MATCH
                }
            } catch (e: Exception) {
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    val pickBackup = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "Reading the backup…"
            try {
                val name = withContext(Dispatchers.IO) { displayName(context, uri) }
                val work = File(context.filesDir, "work/restore-pick-${System.currentTimeMillis()}")
                val dest = File(work, "backup.zip")
                withContext(Dispatchers.IO) { copyUriToFile(context, uri, dest) }
                doRestore(dest.path, name)
            } catch (e: Exception) {
                failAny(e)
            } finally {
                busy = null
            }
        }
    }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data
        val out = doneOutputPath
        if (result.resultCode == Activity.RESULT_OK && uri != null && out != null) {
            scope.launch {
                busy = "Saving your world…"
                try {
                    withContext(Dispatchers.IO) {
                        val stream = context.contentResolver.openOutputStream(uri, "wt")
                            ?: throw IOException("Could not open the destination")
                        stream.use { os -> File(out).inputStream().use { it.copyTo(os) } }
                    }
                    savedFlag = true
                } catch (e: Exception) {
                    failAny(e)
                } finally {
                    busy = null
                }
            }
        }
    }

    fun launchSave() {
        val out = doneOutputPath ?: return
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, File(out).name)
        }
        saveLauncher.launch(intent)
    }

    LaunchedEffect(Unit) {
        try {
            McBridge.ping()
        } catch (e: Exception) {
            failAny(e)
        }
    }

    LaunchedEffect(step) {
        if (step == Step.START) {
            internalBackups = withContext(Dispatchers.IO) {
                File(context.filesDir, "backups").listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".zip") }
                    ?.sortedByDescending { it.lastModified() }
                    ?: emptyList()
            }
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    "Eternalz World Migrator",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Move your phone world's players onto a Bedrock Dedicated " +
                        "Server — keeping inventories, XP and positions.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            busy?.let { msg ->
                Column(Modifier.padding(horizontal = 16.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(msg, style = MaterialTheme.typography.bodySmall)
                }
            }

            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (step) {
                    Step.START -> {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp)) {
                                Text(
                                    "Unofficial community tool",
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    "Not affiliated with Mojang or Microsoft. This app edits " +
                                        "copies of your worlds inside the app and never modifies " +
                                        "the files you pick. Always keep your own backup of " +
                                        "the server world before uploading anything.",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }

                        SectionTitle("1. Pick your original phone world")
                        Text(
                            "Export the world from Minecraft on your phone as a .mcworld file, " +
                                "then pick it here. This is the world whose inventories, XP " +
                                "and positions you want to keep.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Button(
                            onClick = { pickOriginal.launch(arrayOf("*/*")) },
                            enabled = busy == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Pick original world (.mcworld)…") }

                        originalInfo?.let { info ->
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp)) {
                                    Text(originalName ?: "", fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "World version ${versionText(info.version)} • " +
                                            "${info.pointerCount} pointer record(s)",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    info.records.forEach { r ->
                                        Text(
                                            "• ${labelFor(r.key)} — level ${r.level ?: "?"}, " +
                                                r.summary.countsText(),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                            Button(
                                onClick = { step = Step.INSTRUCTIONS },
                                enabled = busy == null,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Continue") }
                        }

                        SectionTitle("Restore a backup instead")
                        Text(
                            "If a migration went wrong, restore the exact server world " +
                                "from before it was applied, then upload that to your server.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        OutlinedButton(
                            onClick = { pickBackup.launch(arrayOf("*/*")) },
                            enabled = busy == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Pick a backup file…") }

                        if (internalBackups.isNotEmpty()) {
                            Text(
                                "Backups saved by this app:",
                                fontWeight = FontWeight.SemiBold,
                            )
                            internalBackups.take(5).forEach { f ->
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "${f.name} (${f.length() / 1024} KB)",
                                        Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    TextButton(
                                        onClick = { doRestore(f.path, f.name) },
                                        enabled = busy == null,
                                    ) { Text("Restore") }
                                }
                            }
                        }
                    }

                    Step.INSTRUCTIONS -> {
                        SectionTitle("2. Put the world on your server and join once")
                        val steps = listOf(
                            "Stop the Bedrock Dedicated Server (BDS) completely.",
                            "Replace the server's world folder (worlds/<name>/) with the " +
                                "contents of your original .mcworld. Keep online-mode=true " +
                                "in server.properties — changing the login mode can change " +
                                "player IDs.",
                            "Start BDS and join the server once with Minecraft.",
                            "Do NOT pick anything up and don't move items in your " +
                                "inventory. Just join, then leave.",
                            "Stop BDS completely and wait until it has fully shut down.",
                            "Download the world from the server as a .mcworld file.",
                            "Come back here and pick that server .mcworld. We'll find " +
                                "the new player record the server created for you.",
                        )
                        steps.forEachIndexed { i, s ->
                            Text("${i + 1}. $s", style = MaterialTheme.typography.bodyMedium)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = joinedDone, onCheckedChange = { joinedDone = it })
                            Text(
                                "I joined once, picked nothing up, left, and stopped the server",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Button(
                            onClick = { pickServer.launch(arrayOf("*/*")) },
                            enabled = joinedDone && busy == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Pick the server world (.mcworld)…") }
                        if (serverName != null) {
                            Text(
                                "Server world picked: $serverName",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        TextButton(
                            onClick = { step = Step.START },
                            enabled = busy == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("← Back") }
                    }

                    Step.MATCH -> {
                        val cmp = compare
                        SectionTitle("3. Match each server player to your original")
                        Text(
                            "We compared your phone world with the server world. Records " +
                                "marked NEW were created by the server when you joined. " +
                                "Match each NEW record to the player it belongs to — the " +
                                "app never guesses for you. Anything left unmatched stays " +
                                "exactly as it is.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (cmp != null && cmp.newKeys.isEmpty()) {
                            InfoCard(
                                "No NEW player records were found. If a player joined and " +
                                    "already has their items, the server recognised their " +
                                    "old record — leave it unmatched. Otherwise check that " +
                                    "the player really joined and the server was stopped " +
                                    "before you downloaded the world."
                            )
                        }
                        if (cmp != null) {
                            val sources = cmp.beforeRecords
                            val targets = cmp.afterRecords.filter { it.kind == "server" }
                            for (target in targets) {
                                Card(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(16.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                labelFor(target.key),
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.weight(1f),
                                            )
                                            if (target.isNew) {
                                                Text(
                                                    "NEW",
                                                    color = MaterialTheme.colorScheme.primary,
                                                    fontWeight = FontWeight.Bold,
                                                    style = MaterialTheme.typography.labelLarge,
                                                )
                                            }
                                        }
                                        Text(
                                            "Level ${target.level ?: "?"} • " +
                                                target.summary.countsText(),
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        Text(
                                            target.key,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        RadioRow(
                                            text = "Leave unchanged",
                                            selected = mappings[target.key].isNullOrEmpty(),
                                        ) { mappings[target.key] = "" }
                                        for (src in sources) {
                                            val takenByOther = mappings.entries.any {
                                                it.key != target.key && it.value == src.key
                                            }
                                            RadioRow(
                                                text = "${labelFor(src.key)} — level " +
                                                    "${src.level ?: "?"}, ${src.summary.countsText()}",
                                                selected = mappings[target.key] == src.key,
                                                enabled = !takenByOther,
                                            ) { mappings[target.key] = src.key }
                                        }
                                    }
                                }
                            }

                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp)) {
                                    Text("Advanced options", fontWeight = FontWeight.SemiBold)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Switch(
                                            checked = allowVersionMismatch,
                                            onCheckedChange = { allowVersionMismatch = it },
                                        )
                                        Column(Modifier.padding(start = 8.dp)) {
                                            Text("Allow different world versions")
                                            Text(
                                                "Only if the server is older than the phone " +
                                                    "world. Updating the server is safer.",
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Switch(
                                            checked = allowOverwrite,
                                            onCheckedChange = { allowOverwrite = it },
                                        )
                                        Column(Modifier.padding(start = 8.dp)) {
                                            Text("Overwrite server records that already have items/XP")
                                            Text(
                                                "Only if you picked something up after " +
                                                    "joining and are sure about the match. " +
                                                "The server record's current items will " +
                                                    "be replaced.",
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                    }
                                }
                            }

                            val selectedCount = mappings.values.count { it.isNotEmpty() }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                OutlinedButton(
                                    onClick = { step = Step.INSTRUCTIONS },
                                    enabled = busy == null,
                                ) { Text("← Back") }
                                Button(
                                    onClick = { runPreview() },
                                    enabled = busy == null && selectedCount > 0,
                                ) { Text("Preview changes ($selectedCount)") }
                            }
                        }
                    }

                    Step.PREVIEW -> {
                        val p = plan
                        SectionTitle("4. Preview — nothing has changed yet")
                        if (p == null) {
                            Text("No preview yet. Go back and choose at least one match.")
                        } else {
                            Text(
                                "Applying writes ${p.putsCount} record(s). The app first " +
                                    "saves a verified backup of the server world inside " +
                                    "the app, writes to a copy, verifies it, and only " +
                                    "then packages your fixed .mcworld.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            for (pair in p.pairs) {
                                Card(Modifier.fillMaxWidth()) {
                                    Column(
                                        Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            "${labelFor(pair.sourceKey)} → ${labelFor(pair.targetKey)}",
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(pair.targetKey, style = MaterialTheme.typography.bodySmall)
                                        Text(
                                            "Level: ${pair.targetNow.level ?: "?"} (server now) → " +
                                                "${pair.result.level ?: "?"} (after) — yours was " +
                                                "${pair.source.level ?: "?"}",
                                        )
                                        Text(
                                            "XP progress after: ${fmt(pair.result.progress)} • " +
                                                "Dimension: ${pair.result.dimension ?: "?"}",
                                        )
                                        Text("Position after: ${pair.result.posText()}")
                                        Text(
                                            "Items after: ${pair.result.countsText()} " +
                                                "(server had ${pair.targetNow.countsText()})",
                                        )
                                        ItemBlock("Inventory", pair.result.inventory)
                                        ItemBlock("Armour", pair.result.armor)
                                        ItemBlock("Offhand", pair.result.offhand)
                                        ItemBlock("Ender chest", pair.result.enderChest)
                                        if (pair.copiedTags.isNotEmpty()) {
                                            Text(
                                                "Taken from your original (${pair.copiedTags.size}): " +
                                                    pair.copiedTags.joinToString(", "),
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                        if (pair.keptTags.isNotEmpty()) {
                                            Text(
                                                "Kept from the server record: " +
                                                    pair.keptTags.joinToString(", "),
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                        if (pair.droppedTags.isNotEmpty()) {
                                            Text(
                                                "Removed (your original has none): " +
                                                    pair.droppedTags.joinToString(", "),
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                        Text(
                                            "Server-only tags left alone: ${pair.serverOnlyTags.size}",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        pair.warnings.forEach { w ->
                                            Text(
                                                "Warning: $w",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                }
                            }

                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp)) {
                                    Text("Pets, leads & villages", fontWeight = FontWeight.SemiBold)
                                    if (p.ownerChangedRecords > 0) {
                                        Text(
                                            "${p.ownerChangedRecords} record(s) will be repointed " +
                                                "to the new server IDs so pets and leads stay yours:",
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        p.ownerRecords.forEach { rec ->
                                            Text("• $rec", style = MaterialTheme.typography.bodySmall)
                                        }
                                    } else {
                                        Text(
                                            "No pet, lead or village references need changing.",
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                    }
                                }
                            }

                            InfoCard(
                                "Untouched: all other player records, every pointer record, " +
                                    "~local_player, blocks and chunks. No player records are " +
                                    "created or deleted. Unmapped players are never changed."
                            )

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = showDetails, onCheckedChange = { showDetails = it })
                                Text("Show the full technical plan")
                            }
                            if (showDetails) {
                                Text(
                                    p.details,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }

                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                OutlinedButton(
                                    onClick = { step = Step.MATCH },
                                    enabled = busy == null,
                                ) { Text("← Back to matching") }
                                Button(
                                    onClick = { showApplyConfirm = true },
                                    enabled = busy == null,
                                ) { Text("Apply migration…") }
                            }
                        }
                    }

                    Step.DONE -> {
                        if (doneIsRestore) {
                            SectionTitle("Backup restored")
                            Text(
                                "This is the exact world from the backup " +
                                    "${doneBackupName ?: ""} — the state before the migration " +
                                    "was applied.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        } else {
                            SectionTitle("Migration applied")
                            Text(
                                "Your players' inventories, XP and positions were copied " +
                                    "onto their server records, and the result was verified " +
                                    "before writing. A backup was saved inside the app" +
                                    (doneBackupName?.let { " ($it)" } ?: "") + ".",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Text(
                            "Next: save the world below, upload it to your server " +
                                "(replace the world folder, don't merge into it), keep " +
                                "online-mode=true, start the server and check in game. " +
                                "Keep the backup until you're happy.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Button(
                            onClick = { launchSave() },
                            enabled = busy == null && doneOutputPath != null,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (doneIsRestore) "Save the restored world (.mcworld)…"
                                else "Save the fixed world (.mcworld)…"
                            )
                        }
                        if (savedFlag) {
                            Text(
                                "Saved. You can now upload it to your server.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        val backupPath = applyResult?.backupPath
                        if (!doneIsRestore && backupPath != null) {
                            OutlinedButton(
                                onClick = {
                                    doRestore(backupPath, applyResult?.backupName ?: "backup")
                                },
                                enabled = busy == null,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Restore the backup instead…") }
                        }
                        OutlinedButton(
                            onClick = { startOver() },
                            enabled = busy == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Start over") }
                    }
                }
            }
        }
    }

    errorDialog?.let { (title, message) ->
        AlertDialog(
            onDismissRequest = { errorDialog = null },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { errorDialog = null }) { Text("OK") }
            },
        )
    }

    if (offerOverwrite) {
        AlertDialog(
            onDismissRequest = { offerOverwrite = false },
            title = { Text("That server record already has items or XP") },
            text = {
                Text(
                    "This usually means something was picked up after joining the " +
                        "server. If you are certain this is the right player, allow " +
                        "overwriting — its current server items will be replaced by " +
                        "your original ones. When in doubt, press Cancel, re-download " +
                        "a fresh server world (join, pick nothing up, stop, download), " +
                        "and try again."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    offerOverwrite = false
                    allowOverwrite = true
                    runPreview()
                }) { Text("Allow overwriting") }
            },
            dismissButton = {
                TextButton(onClick = { offerOverwrite = false }) { Text("Cancel") }
            },
        )
    }

    if (showApplyConfirm) {
        val p = plan
        AlertDialog(
            onDismissRequest = { showApplyConfirm = false },
            title = { Text("Apply this migration?") },
            text = {
                Text(
                    "Plan ${p?.planId ?: ""} — ${p?.putsCount ?: "?"} record(s) will " +
                        "be written. We first save a verified backup of the server " +
                        "world inside the app, then write to a copy and check every " +
                        "record before packaging your fixed .mcworld. Your picked " +
                        "files are never modified."
                )
            },
            confirmButton = {
                TextButton(onClick = { runApply() }) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = { showApplyConfirm = false }) { Text("Not yet") }
            },
        )
    }
}
