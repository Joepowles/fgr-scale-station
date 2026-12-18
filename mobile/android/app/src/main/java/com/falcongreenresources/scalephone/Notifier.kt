package com.falcongreenresources.scalephone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.util.Date

object Notifier {
    const val CHANNEL_WATCHING = "watching"
    const val CHANNEL_TRUCKS = "trucks"
    const val CHANNEL_OTHER = "other"
    const val WATCHING_ID = 1
    private const val REFUSED_ID = 2
    private const val FIRST_ALERT_ID = 100

    const val EXTRA_OPEN_CAMERA = "openCamera"

    fun channels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_WATCHING, "Watching the scale", NotificationManager.IMPORTANCE_MIN).apply {
            description = "Shown while the app keeps its link to the PC; required by Android."
            setShowBadge(false)
        })
        // Silent on purpose: the app plays the truck alert's own buzz and sound (Alarm).
        nm.createNotificationChannel(NotificationChannel(CHANNEL_TRUCKS, "Truck on the scale", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "A truck pulled onto the scale. Its buzz and sound are set in the app."
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        })
        nm.createNotificationChannel(NotificationChannel(CHANNEL_OTHER, "Other scale alerts", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Trucks weighed, the scale not sending."
        })
    }

    private fun openApp(context: Context, camera: Boolean): PendingIntent =
        PendingIntent.getActivity(
            context, if (camera) 1 else 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_OPEN_CAMERA, camera),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun stopRinging(context: Context, id: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, id,
            Intent(context, AlertActionReceiver::class.java).setAction(AlertActionReceiver.STOP).putExtra("id", id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    fun watching(context: Context, state: LinkState): Notification =
        Notification.Builder(context, CHANNEL_WATCHING)
            .setSmallIcon(R.drawable.ic_truck)
            .setContentTitle(if (state is LinkState.Connected) "Watching the scale" else "Not watching the scale")
            .setContentText(state.summary)
            .setOngoing(true)
            .setContentIntent(openApp(context, false))
            .build()

    private var next = 0

    /** An alert, the moment it comes; [withPicture] adds the camera's picture after. Its notification id. */
    fun alert(context: Context, r: Received): Int {
        val id = FIRST_ALERT_ID + (next++ % 50)
        context.getSystemService(NotificationManager::class.java).notify(id, build(context, r, id, null))
        return id
    }

    fun withPicture(context: Context, r: Received, id: Int, picture: Bitmap) {
        context.getSystemService(NotificationManager::class.java).notify(id, build(context, r, id, picture))
    }

    /** Rewrites alert [id] in place, quietly, if it is still in the shade: a notification swiped away stays away. */
    fun rewrite(context: Context, r: Received, id: Int, picture: Bitmap?): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.activeNotifications.none { it.id == id }) return false
        manager.notify(id, build(context, r, id, picture))
        return true
    }

    private fun build(context: Context, r: Received, id: Int, picture: Bitmap?): Notification {
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(r.at))
        val b = Notification.Builder(context, if (r.loud) CHANNEL_TRUCKS else CHANNEL_OTHER)
            .setSmallIcon(R.drawable.ic_truck)
            .setColor(0xFF10B981.toInt())
            .setContentTitle(r.title)
            .setContentText("${r.message} · ${r.pc} · $time")
            .setWhen(r.at)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openApp(context, true))
        if (r.loud) {
            b.setDeleteIntent(stopRinging(context, id))
            b.addAction(Notification.Action.Builder(null, "Got it", stopRinging(context, id)).build())
        }
        if (picture != null) {
            b.setLargeIcon(picture)
            b.style = Notification.BigPictureStyle().bigPicture(picture).also {
                it.setSummaryText("${r.message} · $time")
            }
        }
        return b.build()
    }

    fun refused(context: Context, pc: String) {
        context.getSystemService(NotificationManager::class.java).notify(
            REFUSED_ID,
            Notification.Builder(context, CHANNEL_OTHER)
                .setSmallIcon(R.drawable.ic_truck)
                .setContentTitle("$pc removed this phone")
                .setContentText("Pair with it again from the app to get its alerts.")
                .setAutoCancel(true)
                .setContentIntent(openApp(context, false))
                .build(),
        )
    }
}

/** The camera now, from the PC: a JPEG, or null. */
fun fetchSnapshot(access: CameraAccess, timeoutMs: Int = 15_000): ByteArray? = runCatching {
    val url = URL("${access.base}/snapshot")
    val connection = (access.network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
    connection.connectTimeout = 4_000
    connection.readTimeout = timeoutMs
    connection.setRequestProperty("Authorization", "Bearer ${access.token}")
    try {
        if (connection.responseCode != 200) null else connection.inputStream.use { it.readBytes() }
    } finally {
        connection.disconnect()
    }
}.getOrNull()

fun decodeJpeg(bytes: ByteArray): Bitmap? = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
