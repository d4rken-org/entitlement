package eu.darken.entitlement.android

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File

/** Which process this is, for the rule that the entitlement store only runs in the app's main one. */
enum class ProcessCheck {
    MAIN,
    SECONDARY,

    /**
     * No source knew this process's name. Treated as main: treating it as secondary would switch the app's own
     * billing off, and a secondary process only lands here if every source fails there too.
     */
    UNKNOWN,
}

object MainProcess {

    fun check(context: Context): ProcessCheck {
        val mainName = context.applicationInfo.processName ?: context.packageName
        val sources: List<() -> String?> = if (Build.VERSION.SDK_INT >= 28) {
            listOf({ Application.getProcessName() })
        } else {
            listOf({ runningName(context) }, ::cmdlineName)
        }
        return check(mainName, sources)
    }

    /** The first source that names the process decides; a source that throws or answers blank is skipped. */
    internal fun check(mainName: String, sources: List<() -> String?>): ProcessCheck {
        for (source in sources) {
            val name = try {
                source()
            } catch (_: Exception) {
                null
            }
            if (!name.isNullOrBlank()) return if (name == mainName) ProcessCheck.MAIN else ProcessCheck.SECONDARY
        }
        return ProcessCheck.UNKNOWN
    }

    // Application.getProcessName() is API 28; below it, the running process whose pid is ours.
    private fun runningName(context: Context): String? {
        val pid = Process.myPid()
        return (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
            ?.runningAppProcesses
            ?.firstOrNull { it.pid == pid }
            ?.processName
    }

    // The kernel's record of our command line: the process name, NUL-terminated.
    private fun cmdlineName(): String? {
        val bytes = ByteArray(CMDLINE_MAX)
        var size = 0
        File("/proc/self/cmdline").inputStream().use { input ->
            while (size < bytes.size) {
                val n = input.read(bytes, size, bytes.size - size)
                if (n < 0) break
                size += n
            }
        }
        val end = (0 until size).firstOrNull { bytes[it] == 0.toByte() } ?: size
        return String(bytes, 0, end, Charsets.UTF_8).trim()
    }

    private const val CMDLINE_MAX = 512
}
