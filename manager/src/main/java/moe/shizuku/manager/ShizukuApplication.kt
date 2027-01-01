package moe.shizuku.manager

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import android.util.Log
import com.topjohnwu.superuser.Shell
import moe.shizuku.manager.adb.HuaweiWirelessAdb
import moe.shizuku.manager.adb.LocalAdbRecoveryService
import moe.shizuku.manager.ktx.logd
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.core.util.BuildUtils.atLeast30
import rikka.material.app.LocaleDelegate
import rikka.shizuku.Shizuku

lateinit var application: ShizukuApplication

class ShizukuApplication : Application() {

    companion object {

        init {
            logd("ShizukuApplication", "init")

            Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_REDIRECT_STDERR))
            if (Build.VERSION.SDK_INT >= 28) {
                HiddenApiBypass.setHiddenApiExemptions("")
            }
            if (atLeast30) {
                System.loadLibrary("adb")
            }
        }
    }

    private fun init(context: Context?) {
        ShizukuSettings.initialize(context)
        LocaleDelegate.defaultLocale = ShizukuSettings.getLocale()
        AppCompatDelegate.setDefaultNightMode(ShizukuSettings.getNightMode())
    }

    override fun onCreate() {
        super.onCreate()
        application = this
        init(this)

        // On Huawei the boot receiver is usually blocked by the launch manager, so
        // after a reboot the recovery service would only come back once the app was
        // opened. The server starts this process to hand over its binder, so start
        // the service from here. Android may refuse a foreground service start from
        // the background; then it comes back when the app is opened, as before.
        Shizuku.addBinderReceivedListenerSticky {
            if (!LocalAdbRecoveryService.isApplicable() || !LocalAdbRecoveryService.isEnabled()) return@addBinderReceivedListenerSticky
            try {
                LocalAdbRecoveryService.ensureStarted(this)
            } catch (e: Exception) {
                HuaweiWirelessAdb.recordStatus("could not start the recovery service from the background: $e")
                Log.w("ShizukuApplication", "start recovery service", e)
            }
        }
    }

}
