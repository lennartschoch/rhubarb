package dev.jwise.rhubarb.service

import android.content.Context
import android.content.pm.PackageManager
import dev.jwise.rhubarb.RexApp
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.MessagingReceiver
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

@Serializable
data class UnifiedPushPayload(
    val v: Int = 1,
    val event: String = "blocked",
    val host: String = "",
    val session_id: String = "",
    val block_id: String = "",
    val state: String = "",
    val kind: String? = null,
    val app: String? = null,
    val title: String = "Rex",
    val msg: String = "",
    val where_label: String = "Rex",
    val ts: String = "",
)

/**
 * UnifiedPush receiver delivering push alerts from `rex-sidecar watch-ntfy` through a UnifiedPush
 * distributor (such as the `ntfy` Android app pointing at `https://ntfy.lennart.codes` or `ntfy.sh`),
 * eliminating the need for Rhubarb's persistent [WatchService] foreground connection.
 */
class UnifiedPushReceiver : MessagingReceiver() {

    override fun onNewEndpoint(context: Context, endpoint: PushEndpoint, instance: String) {
        val app = context.applicationContext as? RexApp ?: return
        app.settings.setUnifiedPushEndpoint(endpoint.url, error = null)
        app.settings.setUnifiedPushEnabled(true)
        // Battery preservation: stop and disable persistent WatchService foreground connection.
        if (app.watchEnabled) {
            app.watchEnabled = false
        }
        runCatching { WatchService.stop(context) }
    }

    override fun onRegistrationFailed(context: Context, reason: FailedReason, instance: String) {
        val app = context.applicationContext as? RexApp ?: return
        val msg = when (reason) {
            FailedReason.NETWORK -> "Distributor network error"
            FailedReason.ACTION_REQUIRED -> "Action required in distributor app (open ntfy)"
            FailedReason.VAPID_REQUIRED -> "Distributor requires VAPID"
            FailedReason.INTERNAL_ERROR -> "Distributor internal error"
        }
        app.settings.setUnifiedPushEndpoint(app.settings.upEndpoint.value, error = msg)
    }

    override fun onUnregistered(context: Context, instance: String) {
        val app = context.applicationContext as? RexApp ?: return
        app.settings.setUnifiedPushEndpoint(null, error = null)
        app.settings.setUnifiedPushEnabled(false)
    }

    override fun onMessage(context: Context, message: PushMessage, instance: String) {
        val app = context.applicationContext as? RexApp ?: return
        val payload = parsePayload(message.content) ?: return
        app.notifier.postUnifiedPush(payload)
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parsePayload(raw: ByteArray): UnifiedPushPayload? = runCatching {
            val text = raw.toString(Charsets.UTF_8).trim()
            if (text.isEmpty()) return null
            json.decodeFromString(UnifiedPushPayload.serializer(), text)
        }.getOrNull()
    }
}

data class DistributorInfo(val packageName: String, val label: String)

/** Manages UnifiedPush distributor selection, registration, and mutual exclusion with [WatchService]. */
object UnifiedPushManager {
    fun listDistributors(ctx: Context): List<DistributorInfo> {
        val pm = ctx.packageManager
        return UnifiedPush.getDistributors(ctx)
            .map { pkg ->
                val label = runCatching {
                    val info = pm.getApplicationInfo(pkg, 0)
                    pm.getApplicationLabel(info).toString()
                }.getOrDefault(pkg)
                DistributorInfo(pkg, label)
            }
            // Prefer ntfy distributor first if installed alongside others.
            .sortedByDescending { it.packageName.contains("ntfy", ignoreCase = true) }
    }

    fun enable(ctx: Context, distributorPackage: String) {
        val app = ctx.applicationContext as RexApp
        // Immediately stop WatchService so battery is preserved even while registration completes.
        app.watchEnabled = false
        runCatching { WatchService.stop(ctx) }

        app.settings.setUnifiedPushDistributor(distributorPackage)
        app.settings.setUnifiedPushEnabled(true)
        app.settings.setUnifiedPushEndpoint(app.settings.upEndpoint.value, error = null)
        UnifiedPush.saveDistributor(ctx, distributorPackage)
        UnifiedPush.register(ctx, messageForDistributor = "Rhubarb Rex agent alerts")
    }

    fun disable(ctx: Context) {
        val app = ctx.applicationContext as RexApp
        runCatching { UnifiedPush.unregister(ctx) }
        runCatching { UnifiedPush.removeDistributor(ctx) }
        app.settings.setUnifiedPushEnabled(false)
        app.settings.setUnifiedPushDistributor(null)
        app.settings.setUnifiedPushEndpoint(null, error = null)
    }
}
