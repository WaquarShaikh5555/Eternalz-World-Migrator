package com.eternalz.worldmigrator

import android.app.Application
import com.chaquo.python.PyException
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File

class MigratorApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (!Python.isStarted()) Python.start(AndroidPlatform(this))
    }
}

class PythonBridge(private val application: Application) {
    private val lock = Any()
    private var configured = false

    @Synchronized
    private fun module(): PyObject {
        if (!Python.isStarted()) Python.start(AndroidPlatform(application))
        val module = Python.getInstance().getModule("android_bridge")
        if (!configured) {
            try { System.loadLibrary("mcleveldb") } catch (e: UnsatisfiedLinkError) {
                throw MigrationException("native_library", "The bundled LevelDB engine could not load. Reinstall the arm64-v8a version of this app.", e.message)
            }
            val native = File(application.applicationInfo.nativeLibraryDir, "libmcleveldb.so")
            unwrap(module.callAttr("configure", native.absolutePath))
            configured = true
        }
        return module
    }

    private fun decode(value: PyObject?): Any? {
        if (value == null) return null
        return when (value.type().get("__name__")?.toString()) {
            "NoneType" -> null
            "bool" -> value.toBoolean()
            "int" -> value.toLong()
            "float" -> value.toDouble()
            "str" -> value.toString()
            "dict" -> value.asMap().map { (k, v) -> k.toString() to decode(v) }.toMap()
            "list", "tuple" -> value.asList().map(::decode)
            else -> value.toString()
        }
    }

    private fun unwrap(value: PyObject): Map<*, *> {
        val result = decode(value).map()
        if (result["ok"].bool()) return result
        throw MigrationException(result["code"].text().ifBlank { "migration_error" },
            result["error"].text().ifBlank { "The migration could not finish safely. No picked files were changed." },
            result["details"] as? String)
    }

    private fun call(name: String, vararg args: Any?): Map<*, *> = synchronized(lock) {
        try { unwrap(module().callAttr(name, *args)) } catch (e: MigrationException) { throw e } catch (e: PyException) {
            throw MigrationException("python", "The migration engine could not finish safely. No picked files were changed. Try again with a fresh export.", e.message)
        } catch (e: Exception) {
            throw MigrationException("engine", "The migration engine could not start safely. Reinstall the app and try again.", e.message)
        }
    }

    fun inspect(path: String, workspace: String): WorldInfo = parseWorld(call("inspect_world", path, workspace)["world"])

    fun discover(original: String, server: String, workspace: String): Discovery {
        val m = call("discover", original, server, workspace)
        return Discovery(parseWorld(m["original"]), parseWorld(m["server"]), m["new_players"].list().map(::parsePlayer),
            m["recognized"].list().map { it.text() }, m["message"] as? String)
    }

    fun preview(original: String, server: String, maps: List<String>, overwrite: List<String>, version: Boolean, workspace: String): Plan =
        parsePlan(call("preview", original, server, maps, overwrite, version, workspace))

    fun apply(original: String, server: String, maps: List<String>, overwrite: List<String>, version: Boolean, confirmation: String, workspace: String): Applied {
        val m = call("apply", original, server, maps, overwrite, version, confirmation, workspace)
        return Applied(m["plan_id"].text(), m["output_path"].text(), m["backup_path"].text(), m["backup_files"].int(),
            m["output_files"].int(), m["record_count"].int(), m["output_sha256"].text(), m["backup_sha256"].text(), m["verified"].bool())
    }

    fun restore(backup: String, workspace: String): Restored {
        val m = call("restore", backup, workspace)
        return Restored(m["output_path"].text(), m["output_files"].int(), m["output_sha256"].text(), m["verified"].bool())
    }
}
