package im.manus.universalhost

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads the separately built OMA APK and hands it to Android's package
 * installer. Android still displays its normal confirmation; the host never
 * silently installs another application.
 */
object OmaLauncherInstaller {
    private const val PACKAGE_NAME = "dev.omalauncher"
    private const val APK_URL =
        "https://github.com/vladyslavbokovnia/Universal-application/releases/download/oma-latest/oma-launcher-foss.apk"
    private const val ACTION_INSTALL = "im.manus.universalhost.OMA_INSTALL_RESULT"

    fun installOrLaunch(context: Context) {
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(context, "OMA Launcher требует Android 10 или новее", Toast.LENGTH_LONG).show()
            return
        }

        val launch = context.packageManager.getLaunchIntentForPackage(PACKAGE_NAME)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(context, "Разреши установку приложений из Universal Application и нажми OMA Launcher ещё раз", Toast.LENGTH_LONG).show()
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        }

        Toast.makeText(context, "Скачиваю OMA Launcher…", Toast.LENGTH_SHORT).show()
        Thread {
            val apk = File(context.cacheDir, "oma-launcher-foss.apk")
            try {
                download(apk)
                Handler(Looper.getMainLooper()).post {
                    try {
                        beginInstall(context.applicationContext, apk)
                    } catch (t: Throwable) {
                        apk.delete()
                        Toast.makeText(context, "Не удалось открыть установщик OMA: ${t.message}", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (t: Throwable) {
                apk.delete()
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(context, "Не удалось скачать OMA Launcher: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun download(destination: File) {
        val connection = URL(APK_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = 20000
        connection.readTimeout = 60000
        connection.instanceFollowRedirects = true
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${connection.responseCode}; проверь, опубликован ли релиз OMA")
            }
            val temp = File(destination.parentFile, destination.name + ".part")
            try {
                connection.inputStream.use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                }
                if (!temp.isFile || temp.length() < 1024 * 1024) {
                    throw IllegalStateException("APK отсутствует или загружен не полностью")
                }
                if (destination.exists()) destination.delete()
                if (!temp.renameTo(destination)) throw IllegalStateException("не удалось сохранить APK")
            } finally {
                temp.delete()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun beginInstall(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(PACKAGE_NAME)
        params.setSize(apk.length())
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    @Suppress("DEPRECATION")
                    val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    confirmation?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (confirmation != null) c.startActivity(confirmation)
                    return
                }
                try { c.unregisterReceiver(this) } catch (_: Throwable) { }
                apk.delete()
                if (status == PackageInstaller.STATUS_SUCCESS) {
                    Toast.makeText(c, "OMA Launcher установлен", Toast.LENGTH_LONG).show()
                    c.packageManager.getLaunchIntentForPackage(PACKAGE_NAME)?.let {
                        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        c.startActivity(it)
                    }
                } else {
                    val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "код $status"
                    Toast.makeText(c, "Установка OMA не выполнена: $message", Toast.LENGTH_LONG).show()
                }
            }
        }

        val filter = IntentFilter(ACTION_INSTALL)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }

        try {
            apk.inputStream().use { input ->
                session.openWrite("oma.apk", 0, apk.length()).use { output ->
                    input.copyTo(output)
                    session.fsync(output)
                }
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(
                context, sessionId,
                Intent(ACTION_INSTALL).setPackage(context.packageName),
                flags
            )
            session.commit(pending.intentSender)
        } catch (t: Throwable) {
            try { context.unregisterReceiver(receiver) } catch (_: Throwable) { }
            session.abandon()
            throw t
        } finally {
            session.close()
        }
    }
}
