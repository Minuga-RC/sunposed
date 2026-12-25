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

        Log.i(
            TAG,
            "initializing Sunposed v${BuildConfig.VERSION_NAME} (loader=${BuildConfig.LOADER_VERSION}) " +
                "in ${lpparam.processName}",
        )

        PhoenixLauncherHook.install(lpparam)
        LoaderInjector.install(lpparam)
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
