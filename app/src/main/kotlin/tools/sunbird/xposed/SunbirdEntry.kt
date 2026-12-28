package tools.sunbird.xposed

import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

class SunbirdEntry : IXposedHookZygoteInit, IXposedHookLoadPackage {

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        modulePath = startupParam.modulePath
    }

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        if (lpparam.packageName != DISCORD_PACKAGE) return

        val dataDir = lpparam.appInfo?.dataDir
        val isMainProcess = lpparam.processName == DISCORD_PACKAGE

        Log.i(
            TAG,
            "initializing Sunposed v${BuildConfig.VERSION_NAME} (loader=${BuildConfig.LOADER_VERSION}) " +
                "in ${lpparam.processName}",
        )

        if (isMainProcess) {
            val safeModeReason = SafeMode.checkAndConsume(dataDir)
            if (safeModeReason != null) {
                SafeMode.notifyActive(safeModeReason)
                return
            }
            SafeMode.watchVolumeDown(dataDir)
            PhoenixPrefsGuard.apply(dataDir)
        }

        PhoenixLauncherHook.install(lpparam)
        ReactNativeSkipper.install(lpparam)
        LoaderInjector.install(lpparam, dataDir, isMainProcess)
        IconAliasesHook.install()
    }

    companion object {
        private const val TAG = "Sunposed"
        private const val DISCORD_PACKAGE = "com.discord"

        @Volatile
        var modulePath: String? = null
            private set
    }
}
