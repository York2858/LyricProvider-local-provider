package io.github.proify.lyricon.localprovider.data

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.service.IXposedService
import io.github.proify.lyricon.localprovider.xposed.Constants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal object PlayerScope {
    private const val CACHE_MS = 1_000L
    private val nonPlayers = setOf(Constants.PROVIDER_PACKAGE_NAME, Constants.SYSTEM_UI_PACKAGE, "system", "android")
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var service: IXposedService? = null
    private var lastCheck = -CACHE_MS

    @Volatile var players: Set<String>? = null
        private set

    @Synchronized fun bind(context: Context, binder: IBinder) {
        service = IXposedService.Stub.asInterface(binder)
        lastCheck = -CACHE_MS
        io.launch { refresh(context, force = true) }
    }

    @Synchronized fun refresh(context: Context, force: Boolean = false) {
        val current = service ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastCheck < CACHE_MS) return

        val identity = Binder.clearCallingIdentity()
        try {
            lastCheck = now
            val scope = runCatching { current.scope?.toSet()?.minus(nonPlayers) }
                .onFailure { Log.w("LocalProvider", "Failed to read LSPosed scope", it) }
                .getOrNull()
            applyScope(context, scope)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    @Synchronized internal fun applyScope(context: Context, scope: Set<String>?) {
        val previous = players
        if (previous == scope) return
        players = scope
        ProviderStore(context).refreshHosts(previous.orEmpty() + scope.orEmpty())
        ProviderStore(context).pushToHub()
    }
}
