package com.eternalz.worldmigrator

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Screen { HOME, INSTRUCTIONS, MATCH, PREVIEW, DONE, RESTORE }
enum class ExportKind { OUTPUT, BACKUP, RESTORED }

data class UiState(
    val screen: Screen = Screen.HOME,
    val busy: Boolean = false,
    val error: String? = null,
    val errorDetails: String? = null,
    val notice: String? = null,
    val originalName: String? = null,
    val serverName: String? = null,
    val original: WorldInfo? = null,
    val discovery: Discovery? = null,
    val mapping: Map<String, String> = emptyMap(),
    val overwrite: Set<String> = emptySet(),
    val allowVersionMismatch: Boolean = false,
    val plan: Plan? = null,
    val applied: Applied? = null,
    val backupSaved: Boolean = false,
    val outputSaved: Boolean = false,
    val restoreName: String? = null,
    val restored: Restored? = null,
    val restoredSaved: Boolean = false,
    val backups: List<File> = emptyList(),
    val exportKind: ExportKind? = null,
)

class MigrationViewModel(application: Application) : AndroidViewModel(application) {
    private val files = WorldFiles(application)
    private val bridge = PythonBridge(application)
    private var session = files.newSession()
    private var originalFile: File? = null
    private var serverFile: File? = null
    private var backupFile: File? = null
    private var originalUri: Uri? = null
    private val inputs = mutableListOf<Uri>()
    private val mutable = MutableStateFlow(UiState(backups = files.backups()))
    val state: StateFlow<UiState> = mutable

    private fun runTask(block: suspend () -> Unit) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, error = null, errorDetails = null, notice = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try { block() } catch (e: MigrationException) {
                if (e.details != null) Log.e("Eternalz", e.details, e)
                mutable.update { it.copy(error = e.message, errorDetails = e.details) }
            } catch (e: Exception) {
                Log.e("Eternalz", "Unexpected UI operation failure", e)
                mutable.update { it.copy(error = "The operation could not finish safely. No picked files were changed. Try again.", errorDetails = e.message) }
            } finally { mutable.update { it.copy(busy = false) } }
        }
    }

    fun reset() {
        session = files.newSession(); originalFile = null; serverFile = null; backupFile = null; originalUri = null; inputs.clear()
        mutable.value = UiState(backups = files.backups())
    }

    fun start() { if (mutable.value.screen != Screen.HOME) reset(); mutable.update { it.copy(screen = Screen.HOME, error = null) } }

    fun selectOriginal(uri: Uri) = runTask {
        val name = files.name(uri)
        val copy = files.copyInput(uri, session, "original")
        val world = bridge.inspect(copy.absolutePath, session.absolutePath)
        if (!inputs.contains(uri)) inputs.add(uri)
        originalUri = uri
        originalFile = copy
        serverFile = null
        mutable.update { it.copy(originalName = name, original = world, serverName = null, discovery = null,
            mapping = emptyMap(), overwrite = emptySet(), allowVersionMismatch = false, plan = null, applied = null,
            screen = Screen.INSTRUCTIONS) }
    }

    fun selectServer(uri: Uri) = runTask {
        val original = originalFile ?: throw MigrationException("missing_original", "Choose the original world first.")
        if (originalUri == uri) throw MigrationException("same_world", "Choose the server export, not the original file. The original was not changed.")
        val name = files.name(uri)
        val copy = files.copyInput(uri, session, "server")
        val discovery = bridge.discover(original.absolutePath, copy.absolutePath, session.absolutePath)
        if (!inputs.contains(uri)) inputs.add(uri)
        serverFile = copy
        mutable.update { it.copy(serverName = name, discovery = discovery, mapping = emptyMap(), overwrite = emptySet(),
            allowVersionMismatch = false, plan = null, applied = null, screen = Screen.MATCH) }
    }

    fun setMapping(target: String, source: String?) {
        val current = mutable.value.mapping.toMutableMap()
        if (source.isNullOrBlank()) current.remove(target) else {
            if (current.any { it.key != target && it.value == source }) return
            current[target] = source
        }
        mutable.update { it.copy(mapping = current, plan = null) }
    }

    fun setOverwrite(target: String, enabled: Boolean) {
        val current = mutable.value.overwrite.toMutableSet()
        if (enabled) current.add(target) else current.remove(target)
        mutable.update { it.copy(overwrite = current, plan = null) }
    }

    fun setVersionMismatch(enabled: Boolean) { mutable.update { it.copy(allowVersionMismatch = enabled, plan = null) } }

    private fun maps(): List<String> = mutable.value.mapping.map { (target, source) -> "$source=$target" }

    fun preview() = runTask {
        val original = originalFile ?: throw MigrationException("missing_original", "Choose the original world first.")
        val server = serverFile ?: throw MigrationException("missing_server", "Choose the server world first.")
        if (mutable.value.mapping.isEmpty()) throw MigrationException("no_mapping", "Choose at least one player to migrate. Unmapped players will be left untouched.")
        val state = mutable.value
        val plan = bridge.preview(original.absolutePath, server.absolutePath, maps(), state.overwrite.toList(), state.allowVersionMismatch, session.absolutePath)
        mutable.update { it.copy(plan = plan, screen = Screen.PREVIEW) }
    }

    fun apply(confirmed: Boolean) = runTask {
        if (!confirmed) throw MigrationException("confirmation", "Review the preview and confirm before applying.")
        val original = originalFile ?: throw MigrationException("missing_original", "Choose the original world first.")
        val server = serverFile ?: throw MigrationException("missing_server", "Choose the server world first.")
        val state = mutable.value
        val plan = state.plan ?: throw MigrationException("plan", "Preview the migration before applying.")
        val result = bridge.apply(original.absolutePath, server.absolutePath, maps(), state.overwrite.toList(), state.allowVersionMismatch, plan.planId, session.absolutePath)
        mutable.update { it.copy(applied = result, screen = Screen.DONE, backups = files.backups(), backupSaved = false, outputSaved = false) }
    }

    fun selectBackup(uri: Uri) = runTask {
        val name = files.name(uri)
        val copy = files.copyBackup(uri, session)
        if (!inputs.contains(uri)) inputs.add(uri)
        backupFile = copy
        mutable.update { it.copy(restoreName = name, restored = null, restoredSaved = false, screen = Screen.RESTORE) }
    }

    fun selectInternalBackup(file: File) {
        backupFile = file
        mutable.update { it.copy(restoreName = file.name, restored = null, restoredSaved = false, screen = Screen.RESTORE) }
    }

    fun restore(confirmed: Boolean) = runTask {
        if (!confirmed) throw MigrationException("confirmation", "Confirm that you understand restoring reverts play after the backup.")
        val backup = backupFile ?: throw MigrationException("backup", "Choose a backup file first.")
        val restored = bridge.restore(backup.absolutePath, session.absolutePath)
        mutable.update { it.copy(restored = restored, restoredSaved = false) }
    }

    fun export(kind: ExportKind) { mutable.update { it.copy(exportKind = kind) } }

    fun save(folder: Uri) = runTask {
        val state = mutable.value
        val kind = state.exportKind ?: return@runTask
        val path = when (kind) {
            ExportKind.OUTPUT -> state.applied?.outputPath
            ExportKind.BACKUP -> state.applied?.backupPath
            ExportKind.RESTORED -> state.restored?.outputPath
        } ?: throw MigrationException("missing_output", "The output file is no longer available. Run the operation again.")
        val base = (state.serverName ?: state.originalName ?: state.restoreName ?: "world")
            .substringBeforeLast('.').ifBlank { "world" }
        val suggested = when (kind) {
            ExportKind.OUTPUT -> "$base-migrated.mcworld"
            ExportKind.BACKUP -> "$base-backup.zip"
            ExportKind.RESTORED -> "$base-restored.mcworld"
        }
        val saved = files.export(path, folder, suggested, inputs)
        mutable.update { it.copy(exportKind = null, notice = "Saved $saved. A new file was created; nothing was overwritten.",
            backupSaved = it.backupSaved || kind == ExportKind.BACKUP,
            outputSaved = it.outputSaved || kind == ExportKind.OUTPUT,
            restoredSaved = it.restoredSaved || kind == ExportKind.RESTORED) }
    }

    fun cancelExport() { mutable.update { it.copy(exportKind = null) } }
    fun back() {
        val current = mutable.value.screen
        val target = when (current) {
            Screen.INSTRUCTIONS -> Screen.HOME
            Screen.MATCH -> Screen.INSTRUCTIONS
            Screen.PREVIEW -> Screen.MATCH
            Screen.DONE, Screen.RESTORE -> Screen.HOME
            Screen.HOME -> Screen.HOME
        }
        mutable.update { it.copy(screen = target, error = null, errorDetails = null, notice = null) }
    }

    fun license(): String = try {
        getApplication<Application>().assets.open("licenses/LEVELDB-LICENSE.txt").bufferedReader().use { it.readText() }
    } catch (_: Exception) { "LevelDB license is bundled in this app under assets/licenses/LEVELDB-LICENSE.txt." }
}
