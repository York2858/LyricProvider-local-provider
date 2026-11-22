package io.github.proify.lyricon.localprovider.xposed

import android.app.Application
import android.app.Instrumentation
import java.lang.reflect.Method

internal class HookCall(val instance: Any?, val args: Array<Any?>, var result: Any? = null)

internal interface MethodHooks {
    fun install(
        method: Method,
        before: ((HookCall) -> Unit)? = null,
        after: ((HookCall) -> Unit)? = null
    )
}

internal fun MethodHooks.installPlayerHooks(packageName: String, processName: String, loader: ClassLoader) {
    when (packageName) {
        Constants.PROVIDER_PACKAGE_NAME, "android", "system" -> return
        Constants.SYSTEM_UI_PACKAGE -> if (processName != packageName) return
    }

    val create = Instrumentation::class.java.getMethod("callApplicationOnCreate", Application::class.java)
    install(create, before = { call ->
        val app = call.args[0] as Application
        if (app.packageName == packageName) {
            when (packageName) {
                Constants.SYSTEM_UI_PACKAGE -> NeutronSystemUiCompat.install(loader, this, app)
                Constants.POWERAMP_PACKAGE -> PowerAmp.start(app, this)
                else -> LocalProvider.start(app, processName, this)
            }
        }
    })

    if (packageName != Constants.SYSTEM_UI_PACKAGE) {
        install(Application::class.java.getMethod("onTerminate"), after = { call ->
            if ((call.instance as Application).packageName == packageName) {
                if (packageName == Constants.POWERAMP_PACKAGE) PowerAmp.release() else LocalProvider.release()
            }
        })
    }
}
