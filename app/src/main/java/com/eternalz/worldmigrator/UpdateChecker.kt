package com.eternalz.worldmigrator

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val version: String, // e.g. "1.0.5" (tag with the leading v removed)
    val url: String,
    val sizeBytes: Long,
)

/**
 * Checks GitHub Releases for a newer build and installs it in place.
 *
 * This is the ONLY network use in the app: the migration itself is fully
 * offline. Every failure (no connection, GitHub unreachable, malformed
 * reply) is silent — it just means "no popup", never an error screen.
 * Installing goes through Android's standard package installer with the
 * same signing key, so the app updates over itself and keeps its data
 * (picked worlds are passed through the file picker each time anyway,
 * and backups made inside the app are preserved).
 */
object UpdateChecker {

    private const val LATEST_URL =
        "https://api.github.com/repos/WaquarShaikh5555/Eternalz-World-Migrator/releases/latest"

    fun currentVersion(context: Context): String =
        try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
        } catch (_: Exception) {
            "0"
        }

    fun isNewer(remote: String, local: String): Boolean {
        fun parts(s: String): List<Int> =
            s.trim().removePrefix("v").split('.').map {
                it.takeWhile { ch -> ch.isDigit() }.toIntOrNull() ?: 0
            }
        val a = parts(remote)
        val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    suspend fun checkForUpdate(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(LATEST_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Eternalz-World-Migrator")
                setRequestProperty("Accept", "application/vnd.github+json")
                connectTimeout = 8_000
                readTimeout = 8_000
                instanceFollowRedirects = true
            }
            if (conn.responseCode !in 200..299) return@withContext null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val jo = JSONObject(body)
            val tag = jo.optString("tagName").ifEmpty { jo.optString("tag_name") }
            if (tag.isEmpty() || !isNewer(tag, currentVersion(context))) return@withContext null
            val assets = jo.optJSONArray("assets") ?: return@withContext null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (name.endsWith(".apk", ignoreCase = true) && url.startsWith("https://")) {
                    return@withContext UpdateInfo(
                        version = tag.removePrefix("v"),
                        url = url,
                        sizeBytes = asset.optLong("size"),
                    )
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun download(context: Context, info: UpdateInfo): File =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val dest = File(dir, "update-${info.version}.apk")
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(info.url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "Eternalz-World-Migrator")
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                }
                if (conn.responseCode !in 200..299) {
                    throw IllegalStateException("download failed: HTTP ${conn.responseCode}")
                }
                conn.inputStream.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                dest
            } finally {
                conn?.disconnect()
            }
        }

    /**
     * Opens the system installer for [apk]. Returns false when Android
     * first needs the one-time "install unknown apps" permission for this
     * app — in that case the permission screen has already been opened and
     * the user just taps Install again when they come back.
     */
    fun install(context: Context, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.packageName),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return false
        }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".provider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }
}
