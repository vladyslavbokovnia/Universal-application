package im.manus.universalhost

import android.app.*
import android.content.Intent
import android.os.*

/** Держит процесс и процессор активными, пока открыт браузер. */
class BrowserKeepService : Service() {
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        val b = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel("keep", "🌐", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, "keep")
        } else Notification.Builder(this)
        val stop = PendingIntent.getService(this, 0, Intent(this, BrowserKeepService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        startForeground(4711, b.setSmallIcon(android.R.drawable.ic_menu_view).setContentTitle("🌐 🔋")
            .addAction(Notification.Action.Builder(null, "⏹", stop).build()).build())
        if (lock == null) lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UniversalHost:Browser").apply { setReferenceCounted(false); acquire() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        lock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
