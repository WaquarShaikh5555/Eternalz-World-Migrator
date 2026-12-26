package com.eternalz.worldmigrator

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.util.UUID

class WorldFiles(private val context: Context) {
    private val root = File(context.filesDir, "eternalz")

    fun newSession(): File = File(root, UUID.randomUUID().toString()).also { it.mkdirs() }

    fun name(uri: Uri): String = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: uri.lastPathSegment ?: "world.mcworld"
    } catch (_: Exception) { uri.lastPathSegment ?: "world.mcworld" }

    fun copyInput(uri: Uri, session: File, role: String): File {
        val dest = File(session, "$role.mcworld")
        val temp = File(session, "$role.tmp")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw MigrationException("picker", "The app could not open that file. Download it to this device and choose it again.")
            input.use { source -> temp.outputStream().use { target -> source.copyTo(target) } }
            if (!temp.renameTo(dest)) throw MigrationException("storage", "The app could not save a private copy. Free some space and try again.")
            return dest
        } catch (e: MigrationException) { throw e } catch (e: Exception) {
            throw MigrationException("picker", "The app could not read that file. Download it to this device and choose it again.", e.message)
        } finally { temp.delete() }
    }

    fun copyBackup(uri: Uri, session: File): File = copyInput(uri, session, "restore-backup")

    fun backups(): List<File> = root.listFiles()?.flatMap { session ->
        File(session, "backups").listFiles()?.filter { it.isFile && it.name.endsWith(".zip") } ?: emptyList()
    }?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun export(path: String, folder: Uri, suggested: String, inputs: List<Uri>): String {
        val source = File(path)
        if (!source.isFile) throw MigrationException("missing_output", "The output file is no longer available. Run the migration or restore again.")
        val dir = DocumentFile.fromTreeUri(context, folder)
        if (dir == null || !dir.canWrite()) throw MigrationException("picker", "The app cannot write to that folder. Choose a folder where you can save files.")
        val clean = suggested.replace(Regex("[\\/\u0000]"), "_").ifBlank { "world.mcworld" }
        val dot = clean.lastIndexOf('.')
        val base = if (dot > 0) clean.substring(0, dot) else clean
        val ext = if (dot > 0) clean.substring(dot) else ".mcworld"
        var name = clean
        var index = 1
        while (dir.findFile(name) != null) name = "$base-${index++}$ext"
        val doc = dir.createFile("application/zip", name)
            ?: throw MigrationException("picker", "The app could not create a new file in that folder. Choose another folder.")
        if (inputs.any { sameDocument(it, doc.uri) }) throw MigrationException("picker", "The output cannot replace a picked input. Choose another folder.")
        try {
            val stream = context.contentResolver.openOutputStream(doc.uri, "wt")
                ?: throw MigrationException("picker", "The app could not write to that folder. Choose another folder.")
            stream.use { target -> source.inputStream().use { input -> input.copyTo(target) } }
            return name
        } catch (e: MigrationException) { doc.delete(); throw e } catch (e: Exception) {
            doc.delete(); throw MigrationException("picker", "The app could not save the file. Free some space and try another folder.", e.message)
        }
    }

    private fun sameDocument(a: Uri, b: Uri): Boolean {
        if (a == b) return true
        return try { a.authority == b.authority && DocumentsContract.getDocumentId(a) == DocumentsContract.getDocumentId(b) } catch (_: Exception) { false }
    }
}
