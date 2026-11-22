package io.github.proify.lyricon.localprovider.data

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** An explicit wake-up lets a trusted hooked player restart delivery after the UI is closed. */
class PreferenceWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val sender = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("sender", PendingIntent::class.java)
            else @Suppress("DEPRECATION") (intent.getParcelableExtra("sender") as? PendingIntent)
        sender ?: return
        PlayerScope.refresh(context)
        val enabled = PlayerScope.players.orEmpty()
        val player = sender.creatorPackage ?: return
        if (player in enabled) {
            runCatching { context.grantUriPermission(player, ProviderStore.URI, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        // The player's durable outbox retries once the app has started and can resolve the provider.
    }
}
