package eu.darken.entitlement.android

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import eu.darken.entitlement.core.ForegroundSource

/**
 * The process coming to the foreground: ProcessLifecycleOwner's ON_START. Its addObserver must run on the main thread,
 * so registration is posted to the main looper whatever thread builds the store.
 */
class ProcessForeground : ForegroundSource {
    override fun register(onForeground: () -> Unit) {
        Handler(Looper.getMainLooper()).post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) = onForeground()
                },
            )
        }
    }
}
