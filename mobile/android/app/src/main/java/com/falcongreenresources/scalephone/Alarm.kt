package com.falcongreenresources.scalephone

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The truck alert's own buzz and sound, played by the app rather than by the
 * notification, so the pattern is ours (Android lets a notification channel's
 * pattern be set only once) and it can repeat until it is seen. The
 * notification beside it is silent.
 *
 * Without "through silent", it follows the phone: sound and buzz with the
 * ringer on, buzz only on vibrate, nothing on silent or in Do Not Disturb.
 * With it, it rings and buzzes as an alarm, as an alarm clock does.
 */
object Alarm {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var player: MediaPlayer? = null
    private var wake: PowerManager.WakeLock? = null

    /** Ringing "until tapped" stops by itself after this long. */
    private const val LONGEST_MS = 60_000L
    private const val GAP_MS = 900L

    val ringing get() = job?.isActive == true

    fun ring(context: Context, style: AlarmStyle = Store.style) {
        stop(context)
        val app = context.applicationContext
        val (sound, buzz) = allowed(app, style)
        if (!sound && !buzz) return
        wake = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "falconscale:alarm")
            .apply { acquire(LONGEST_MS + 5_000) }
        val pattern = Buzz.byId(style.buzz)
        val times = when (style.repeat) { "once" -> 1; "three" -> 3; else -> Int.MAX_VALUE }
        job = scope.launch {
            val started = System.currentTimeMillis()
            var round = 0
            while (round < times && System.currentTimeMillis() - started < LONGEST_MS) {
                round++
                if (buzz) vibrate(app, pattern.timings)
                val soundMs = if (sound) play(app, style) else 0L
                delay(maxOf(pattern.millis, soundMs) + GAP_MS)
            }
            release(app)
        }
    }

    fun stop(context: Context) {
        job?.cancel()
        job = null
        release(context.applicationContext)
    }

    private fun release(context: Context) {
        player?.runCatching { stop(); release() }
        player = null
        vibrator(context).cancel()
        wake?.runCatching { if (isHeld) release() }
        wake = null
    }

    /** Whether to sound and whether to buzz, as the phone is set now. */
    private fun allowed(context: Context, style: AlarmStyle): Pair<Boolean, Boolean> {
        val hasTone = style.tone != Tone.NONE
        if (style.throughSilent) return hasTone to true
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (notifications.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL) return false to false
        return when ((context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> hasTone to true
            AudioManager.RINGER_MODE_VIBRATE -> false to true
            else -> false to false
        }
    }

    private fun vibrator(context: Context): Vibrator =
        if (Build.VERSION.SDK_INT >= 31) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

    private fun vibrate(context: Context, timings: LongArray) {
        val effect = VibrationEffect.createWaveform(timings, -1)
        val v = vibrator(context)
        // As an alarm: a background app's other vibrations may be dropped,
        // and whether to buzz at all was decided above.
        if (Build.VERSION.SDK_INT >= 33) {
            v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
        }
    }

    /** Starts the sound; how long it lasts, in ms. */
    private fun play(context: Context, style: AlarmStyle): Long {
        val uri = toneUri(context, style.tone) ?: return 0
        player?.runCatching { release() }
        val usage = if (style.throughSilent) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_NOTIFICATION_EVENT
        return runCatching {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                setDataSource(context, uri)
                setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
                prepare()
                start()
                player = this
            }.duration.toLong().coerceIn(0, 30_000)
        }.getOrDefault(0)
    }

    fun toneUri(context: Context, tone: String): Uri? = when {
        tone.startsWith(Tone.PHONE_PREFIX) -> Uri.parse(tone.removePrefix(Tone.PHONE_PREFIX))
        else -> Tone.all.firstOrNull { it.id == tone }?.raw?.let { Uri.parse("android.resource://${context.packageName}/$it") }
    }
}
