package im.manus.universalhost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/** Keeps the voice process alive and the CPU awake while listening or speaking with the display off. */
class VoiceForegroundService : Service() {
    companion object {
        private const val CHANNEL_ID = "voice_background"
        private const val NOTIFICATION_ID = 4176
        private const val ACTION_ACTIVE = "im.manus.universalhost.voice.ACTIVE"
        private const val ACTION_IDLE = "im.manus.universalhost.voice.IDLE"

        @JvmStatic fun active(context: Context) = dispatch(context, ACTION_ACTIVE)
        @JvmStatic fun idle(context: Context) = dispatch(context, ACTION_IDLE)
        @JvmStatic fun stop(context: Context) {
            context.stopService(Intent(context, VoiceForegroundService::class.java))
        }

        private fun dispatch(context: Context, action: String) {
            val intent = Intent(context, VoiceForegroundService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private val releaseLater = Runnable { releaseWakeLock() }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Voice в фоне", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, notification())
        when (intent?.action) {
            ACTION_ACTIVE -> {
                handler.removeCallbacks(releaseLater)
                acquireWakeLock()
            }
            ACTION_IDLE -> {
                handler.removeCallbacks(releaseLater)
                handler.postDelayed(releaseLater, 60_000L)
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
            else Notification.Builder(this)
        return builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Voice")
            .setContentText("Голосовой диалог работает в фоне")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun acquireWakeLock() {
        val current = wakeLock
        if (current != null && current.isHeld) {
            current.acquire(30 * 60 * 1000L)
            return
        }
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UniversalHost:Voice").apply {
            setReferenceCounted(false)
            acquire(30 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        val current = wakeLock ?: return
        try { if (current.isHeld) current.release() } catch (_: Throwable) {}
        wakeLock = null
    }

    override fun onDestroy() {
        handler.removeCallbacks(releaseLater)
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
