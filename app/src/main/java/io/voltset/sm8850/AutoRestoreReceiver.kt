package io.voltset.sm8850

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Optional Android-side hook that triggers `voltset.sh auto_restore --recheck` on boot completion
 * and shutdown when the user explicitly enabled auto-restore.
 *
 * Uses a local preference mirror so no `su` process is ever spawned when auto-restore is disabled,
 * and delegates all safety checks (pdp_cdb SHA-256, CDT Key 7, abnormal boot_reason circuit breaker,
 * flock serialization) to `voltset.sh`.
 */
internal class AutoRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val isBoot = action == Intent.ACTION_BOOT_COMPLETED
        val isShutdown = action == Intent.ACTION_SHUTDOWN
        if (!isBoot && !isShutdown) return

        val appContext = context.applicationContext
        if (!isLocalEnabled(appContext)) return

        val pendingResult = goAsync()
        val timeoutSeconds = if (isShutdown) 6L else 25L
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                runCatching {
                    RootBackend(appContext).runAutoRestoreRecheck(timeoutSeconds)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "voltset_auto_restore"
        private const val KEY_ENABLED = "enabled"

        fun isLocalEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)

        fun setLocalEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                putBoolean(KEY_ENABLED, enabled)
            }
        }
    }
}
