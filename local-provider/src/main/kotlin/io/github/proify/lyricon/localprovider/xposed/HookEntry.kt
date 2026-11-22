/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.lyricon.localprovider.xposed

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Method

class HookEntry : XposedModule() {
    private lateinit var hostProcessName: String

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        hostProcessName = param.processName
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage) return
        val hooks = object : MethodHooks {
            override fun install(method: Method, before: ((HookCall) -> Unit)?, after: ((HookCall) -> Unit)?) {
                hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val call = HookCall(chain.thisObject, chain.args.toTypedArray())
                    before?.invoke(call)
                    call.result = if (before == null) chain.proceed() else chain.proceed(call.args)
                    after?.invoke(call)
                    call.result
                }
            }
        }
        hooks.installPlayerHooks(param.packageName, hostProcessName, param.classLoader)
    }
}
