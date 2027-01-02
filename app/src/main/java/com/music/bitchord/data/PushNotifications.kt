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
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.music.bitchord.MainActivity
import com.music.bitchord.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Firebase push for developer announcements.
 *
 * The developer posts from the dashboard; khant-api broadcasts to the FCM
 * topic [TOPIC], so no device tokens are stored server-side. Every install
 * subscribes to that topic on launch. Tapping a notification opens the app,
 * where the Home bell shows the announcement itself.
 *
 * Until app/google-services.json is supplied FirebaseApp is uninitialised
 * and every entry point here is a no-op rather than a crash.
 */
object PushNotifications {

    const val TOPIC = "announcements"
    const val CHANNEL_ID = "announcements"

    fun init(context: Context) {
        val appContext = context.applicationContext
        ensureChannel(appContext)
        if (FirebaseApp.getApps(appContext).isEmpty()) return
        runCatching {
            FirebaseMessaging.getInstance().subscribeToTopic(TOPIC)
        }
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Announcements",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Announcements from the BeatBliss developer"
            },
        )
    }

    fun show(context: Context, title: String, body: String) {
        if (title.isBlank() && body.isBlank()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_ANNOUNCEMENTS, true)
        }
        val pending = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(title.ifBlank { "BeatBliss" })
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }

    const val EXTRA_OPEN_ANNOUNCEMENTS = "open_announcements"

    /** Bumped when a push tap asks for the announcements sheet (warm or cold). */
    private val _openRequests = MutableStateFlow(0)
    val openRequests: StateFlow<Int> = _openRequests.asStateFlow()

    fun consume(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_ANNOUNCEMENTS, false) == true) {
            intent.removeExtra(EXTRA_OPEN_ANNOUNCEMENTS)
            _openRequests.value += 1
        }
    }
    private const val NOTIFICATION_ID = 4201
}

class BeatBlissMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        // Topic broadcast needs no token storage; just re-subscribe.
        runCatching { FirebaseMessaging.getInstance().subscribeToTopic(PushNotifications.TOPIC) }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val title = message.notification?.title
            ?: message.data["title"].orEmpty()
        val body = message.notification?.body
            ?: message.data["body"].orEmpty()
        PushNotifications.show(this, title, body)
        // Keep the bell badge/list fresh for when the user opens the app.
        Announcements.refresh(this)
    }
}
