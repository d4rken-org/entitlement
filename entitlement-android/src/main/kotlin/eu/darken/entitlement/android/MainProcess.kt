package eu.darken.entitlement.android

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process

/** Whether this is the app's main process, the only one where the entitlement store may run. */
object MainProcess {

    fun isMain(context: Context): Boolean {
        val mainName = context.applicationInfo.processName ?: context.packageName
        return isMain(mainName) { currentName(context) }
    }

    /**
     * A process whose name can't be found counts as the main one: counting it as another would switch the app's own
     * billing off, and a secondary process is only misread when its own name can't be found either.
     */
    internal fun isMain(mainName: String, currentName: () -> String?): Boolean {
        val name = try {
            currentName()
        } catch (_: Exception) {
            null
        }
        return name == null || name == mainName
    }

    // Application.getProcessName() is API 28; below it, the running process whose pid is ours.
    private fun currentName(context: Context): String? = if (Build.VERSION.SDK_INT >= 28) {
        Application.getProcessName()
    } else {
        val pid = Process.myPid()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
            ?.runningAppProcesses
            ?.firstOrNull { it.pid == pid }
            ?.processName
    }
}
