package io.github.proify.lyricon.localprovider.xposed

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/** Optional SystemUI scope. Bridge still reads and displays the player's original lyricInfo. */
internal object NeutronSystemUiCompat {
    private const val SELECTOR = "com.oplus.systemui.media.controls.pipeline.MediaActionPrioritySelectorImpl"
    private const val ACTIVE_SESSION_CACHE_MS = 1_000L
    private val loggedSupport = AtomicBoolean()
    private val sessionLock = Any()

    @Volatile
    private var cachedSession = CachedSession(null, 0L)

    fun install(loader: ClassLoader, hooks: MethodHooks, context: Context) {
        val selector = runCatching { Class.forName(SELECTOR, false, loader) }.getOrNull()
        if (selector == null) {
            log("OPlus lyric selector unavailable")
            return
        }
        val entranceCurrent = install(hooks, selector, "getLyricEntrance",
            Int::class.javaPrimitiveType!!, String::class.java) { call ->
            handleEntrance(call, context)
        }
        val entranceLegacy = install(hooks, selector, "getLyricEntrance",
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, String::class.java) { call ->
            handleEntrance(call, context)
        }
        val supportCurrent = install(hooks, selector, "resolveLyricSupport",
            Boolean::class.javaPrimitiveType!!, String::class.java, MediaMetadata::class.java) { call ->
            handleSupport(call)
        }
        val supportLegacy = install(hooks, selector, "resolveLyricSupport",
            Boolean::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
            String::class.java, MediaMetadata::class.java) { call ->
            handleSupport(call)
        }
        log(
            "Neutron lockscreen hooks installed: entrance=$entranceCurrent/$entranceLegacy, " +
                "support=$supportCurrent/$supportLegacy"
        )
    }

    private fun handleEntrance(call: HookCall, context: Context) {
        val result = call.result as? Int ?: return
        val player = call.stringArgument() ?: return
        val resolved = NeutronLockscreenPolicy.entrance(result, player) { activeNeutronLyrics(context) }
        if (result != resolved) call.result = resolved
    }

    private fun handleSupport(call: HookCall) {
        val result = call.result as? Boolean ?: return
        val player = call.stringArgument() ?: return
        val metadata = call.args.firstOrNull { it is MediaMetadata } as? MediaMetadata
        val resolved = NeutronLockscreenPolicy.support(result, player) {
            metadata?.getString("lyricInfo")
        }
        if (result != resolved) {
            call.result = resolved
            if (loggedSupport.compareAndSet(false, true)) {
                log("Enabled lyric display for Neutron with Local Provider metadata")
            }
        }
    }

    private fun install(hooks: MethodHooks, selector: Class<*>, name: String, resultType: Class<*>, vararg params: Class<*>,
                        handle: (HookCall) -> Unit): Boolean = runCatching {
        val method = selector.getDeclaredMethod(name, *params)
        if (method.returnType != resultType || Modifier.isStatic(method.modifiers)) return false
        hooks.install(method, after = handle)
        true
    }.getOrDefault(false)

    private fun activeNeutronLyrics(context: Context): String? {
        val now = SystemClock.elapsedRealtime()
        val current = cachedSession
        val controller = if (now - current.capturedAt <= ACTIVE_SESSION_CACHE_MS) {
            current.controller
        } else {
            synchronized(sessionLock) {
                val refreshedAt = SystemClock.elapsedRealtime()
                val cached = cachedSession
                if (refreshedAt - cached.capturedAt <= ACTIVE_SESSION_CACHE_MS) {
                    cached.controller
                } else {
                    context.getSystemService(MediaSessionManager::class.java)
                        ?.getActiveSessions(null)
                        ?.firstOrNull { it.packageName == Constants.NEUTRON_PLAYER_PACKAGE }
                        .also { cachedSession = CachedSession(it, refreshedAt) }
                }
            }
        }
        return controller?.metadata?.getString("lyricInfo")
    }

    private fun HookCall.stringArgument(): String? =
        args.firstOrNull { it is String } as? String

    private data class CachedSession(val controller: MediaController?, val capturedAt: Long)

    private fun log(message: String) = Log.i("LocalProvider.NeutronUI", message)
}
