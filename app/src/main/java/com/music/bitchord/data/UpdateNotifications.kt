package com.music.bitchord.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.music.bitchord.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * The background half of [AppUpdateChecker]: the launch check only reaches
 * someone who opens the app, so a periodic worker asks the same checker every
 * few hours and posts one "New Update" notification per version for someone
 * who hasn't. Tapping it opens the app, where the usual update dialog takes
 * over — a cold launch shows it on its own once the launch check lands, and
 * [UpdateDeepLink] carries the request for a launch that was already running.
 *
 * On by default. The switch lives in Settings (Miscellaneous) and turning it
 * off cancels both the schedule and any notification still standing.
 *
 * The setting and the last notified version live in this file's own
 * preferences rather than [com.music.bitchord.data.settings.AppSettings]: the
 * worker can wake the process on its own and needs both answers without
 * depending on settings having been loaded first.
 */
object UpdateNotifications {

    private const val PREFS = "update_notifications"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_NOTIFIED_VERSION = "notified_version"

    private const val PERIODIC_WORK = "app_update_check"

    /** Between checks; Android batches the run into the last [FLEX_HOURS]. */
    private const val PERIOD_HOURS = 6L
    private const val FLEX_HOURS = 2L

    private const val CHANNEL_ID = "app_updates"

    /** Distinct from downloads' and uploads', which their own files own. */
    private const val NOTIFICATION_ID = 0x8177

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Whether update notifications are wanted. On until switched off. */
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    /**
     * Records the switch and acts on it now: on (re)schedules the periodic
     * check, off cancels the schedule and clears a notification still in the
     * shade — it was asking for the thing just switched off.
     */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        val app = context.applicationContext
        if (enabled) {
            schedule(app)
        } else {
            runCatching { WorkManager.getInstance(app).cancelUniqueWork(PERIODIC_WORK) }
            runCatching {
                app.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            }
        }
    }

    /**
     * Arms the periodic check at startup when the switch is on. KEEP, so a
     * launch never pushes the next check back — someone who opens the app
     * every day still gets the background cadence, and the launch check
     * covers them in the meantime anyway. Off, this never touches
     * WorkManager, which is initialised on demand for that reason (see
     * [com.music.bitchord.download.PlaylistSync.init]).
     */
    fun init(context: Context) {
        val app = context.applicationContext
        if (!isEnabled(app)) return
        // Off the startup path: enqueueing is quick, but the first
        // WorkManager touch of the process is not the first frame's problem.
        CoroutineScope(Dispatchers.Default).launch { schedule(app) }
    }

    private fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(
            PERIOD_HOURS,
            TimeUnit.HOURS,
            FLEX_HOURS,
            TimeUnit.HOURS,
        ).setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build(),
        ).build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }

    /** Cancels the schedule; the worker calls this when it finds itself off. */
    internal fun cancel(context: Context) {
        runCatching {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK)
        }
    }

    /** The version a notification already went out for, if any. */
    internal fun notifiedVersion(context: Context): String? =
        prefs(context).getString(KEY_NOTIFIED_VERSION, null)

    internal fun markNotified(context: Context, version: String) {
        prefs(context).edit().putString(KEY_NOTIFIED_VERSION, version).apply()
    }

    /**
     * Posts the "New Update" notification for [info]. Returns whether it
     * actually went out: without the notification permission (or with the
     * channel switched off in system settings) nothing is posted and the
     * version is left unmarked, so a later check can still announce it once
     * notifications are allowed again.
     */
    internal fun post(context: Context, info: AppUpdateChecker.UpdateInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        return runCatching {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.update_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = context.getString(R.string.update_channel_description)
                },
            )
            // The user may have muted this channel alone; that is a no, and
            // the version stays unannounced rather than being spent on a
            // notification nobody saw.
            if (manager.getNotificationChannel(CHANNEL_ID)?.importance ==
                NotificationManager.IMPORTANCE_NONE
            ) {
                return@runCatching false
            }
            // The tag's "-beatbliss" marks the release, not the version the
            // user is being offered — show the plain number, as Settings does.
            val version = info.version.substringBefore('-')
            val size = info.apkSize?.takeIf { it > 0 }
            val text = if (size != null) {
                context.getString(
                    R.string.update_notification_text_size,
                    version,
                    formatSizeMb(size),
                )
            } else {
                context.getString(R.string.update_notification_text, version)
            }
            val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?.apply {
                    putExtra(UpdateDeepLink.EXTRA_SHOW_UPDATE, true)
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                ?.let {
                    PendingIntent.getActivity(
                        context,
                        NOTIFICATION_ID,
                        it,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                }
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification_logo)
                .setContentTitle(context.getString(R.string.update_notification_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    /** The same rounding the update dialog gives the download size. */
    private fun formatSizeMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 100) "%.0f".format(Locale.ROOT, mb) else "%.1f".format(Locale.ROOT, mb)
    }
}

/**
 * The scheduled half of [UpdateNotifications]; every period ends up here.
 *
 * Reuses [AppUpdateChecker.check] rather than asking GitHub again its own
 * way, so the background answer can never disagree with the dialog's. A
 * failed or empty check is not retried — the next period is soon enough, and
 * retrying a release page that is simply unreachable would only spend
 * battery agreeing with itself.
 */
class UpdateCheckWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Turned off in a run of the app that died before it could cancel this.
        if (!UpdateNotifications.isEnabled(applicationContext)) {
            UpdateNotifications.cancel(applicationContext)
            return Result.success()
        }
        AppUpdateChecker.check()
        val info = AppUpdateChecker.available.value ?: return Result.success()
        // One notification per version, however many periods it stays
        // uninstalled through.
        if (info.version == UpdateNotifications.notifiedVersion(applicationContext)) {
            return Result.success()
        }
        if (UpdateNotifications.post(applicationContext, info)) {
            UpdateNotifications.markNotified(applicationContext, info.version)
        }
        return Result.success()
    }
}

/**
 * A request from the update notification to show the update dialog.
 *
 * The same relay [com.music.bitchord.playback.PlayerDeepLink] is, and for the
 * same reason: whether the dialog is up is a `remember`ed boolean inside the
 * composition, and the singleTask activity receives the tap through
 * `onCreate` on a cold launch and `onNewIntent` on every other one, so both
 * relay through here and the composition watches this. A cold launch needs
 * no help — the launch check raises the dialog once — but a tap that merely
 * brings a running app forward would otherwise land on whatever was open,
 * the dialog having already had its once-per-launch showing.
 */
object UpdateDeepLink {

    /** Set on the update notification's intent. Nothing else sets it. */
    const val EXTRA_SHOW_UPDATE = "beatbliss.showUpdate"

    private val _pending = MutableStateFlow(false)

    /** Whether a request is outstanding. Cleared by [handled]. */
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    /** Reads an incoming intent, and reports whether it asked for the dialog. */
    fun consume(intent: Intent?): Boolean {
        if (intent == null || !intent.getBooleanExtra(EXTRA_SHOW_UPDATE, false)) return false
        // Cleared off the intent as well: a singleTask activity keeps the
        // intent that launched it, and left in place a notification tap would
        // reopen the dialog after every configuration change.
        intent.removeExtra(EXTRA_SHOW_UPDATE)
        _pending.value = true
        return true
    }

    /** Called once the dialog has actually been shown. */
    fun handled() {
        _pending.value = false
    }
}
