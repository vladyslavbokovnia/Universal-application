package im.manus.universalhost

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/**
 * Built-in entry for the separately packaged OMA Android application.
 * OMA is not a DEX plugin: its activities and native Linux runtime remain
 * inside its own APK and are started through Android's package manager.
 */
class OmaLauncherPlugin : IPlugin {
    companion object {
        const val PACKAGE_NAME = "dev.omalauncher"
        const val RELEASE_PAGE = "https://github.com/vladyslavbokovnia/Universal-application/releases/tag/oma-latest"
    }

    override val name = "OMA Launcher"
    override val version = 1
    override val description = "Полноценное Linux-окружение OMA Launcher"
    override val iconName = "oma"

    override fun init(context: Context) = Unit
    override fun stop() = Unit

    override fun execute(data: Map<String, Any>?): Any? {
        val context = data?.get("context") as? Context ?: return false
        return launch(context)
    }

    fun launch(context: Context): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(PACKAGE_NAME)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            return true
        }
        val page = Intent(Intent.ACTION_VIEW, Uri.parse(RELEASE_PAGE))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(page)
        return false
    }

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE_NAME, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}
