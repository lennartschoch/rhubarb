package dev.jwise.rhubarb

import android.app.Application
import android.content.Context
import dev.jwise.rhubarb.rex.ConnState
import dev.jwise.rhubarb.rex.RexControl
import dev.jwise.rhubarb.rex.RexHub
import dev.jwise.rhubarb.service.Notifier
import dev.jwise.rhubarb.ssh.SshEndpoint
import dev.jwise.rhubarb.ssh.SshKeyStore
import dev.jwise.rhubarb.ssh.SshTunnel
import dev.jwise.rhubarb.ssh.SshTunnelPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class RexApp : Application() {
    // A failure in background work is logged, never fatal (it would also kill the alerts service).
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default +
        kotlinx.coroutines.CoroutineExceptionHandler { _, e -> android.util.Log.e("Rhubarb", "background task failed", e) })
    lateinit var notifier: Notifier
        private set
    lateinit var settings: Settings
        private set
    lateinit var sshKeys: SshKeyStore
        private set

    private val _hub = MutableStateFlow<RexHub?>(null)
    val hub: StateFlow<RexHub?> = _hub

    /** Block currently open on screen; its notifications are suppressed. */
    @Volatile var visibleBlockId: String? = null

    /** True while Rhubarb's UI is on screen (between the activity's onStart and onStop). */
    @Volatile var foreground = false

    private var reconcileJob: kotlinx.coroutines.Job? = null

    /** Number of reasons to keep the connection open (UI visible, watcher service running). */
    private var holds = 0

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = Settings(this)
        sshKeys = SshKeyStore(this)
        RexControl.sshAuthProvider = sshKeys.authProvider()
        notifier = Notifier(this)
        notifier.createChannels()
    }

    private val prefs get() = getSharedPreferences("rex", Context.MODE_PRIVATE)

    var serverUrl: String?
        get() = prefs.getString("server", null)
        set(v) {
            prefs.edit().putString("server", v).apply()
            _hub.value?.stop(); _hub.value = null; reconcileJob?.cancel(); notifier.cancelAllWorking()
            if (holds > 0) ensureHub()
        }

    var watchEnabled: Boolean
        get() = prefs.getBoolean("watch", false)
        set(v) { prefs.edit().putBoolean("watch", v).apply() }

    var notifyDone: Boolean
        get() = prefs.getBoolean("notify_done", true)
        set(v) { prefs.edit().putBoolean("notify_done", v).apply() }

    /** Switch to another Rex server, e.g. one from the server's own hosts list. */
    fun switchServer(url: String, label: String?) {
        // Keep the current host in the known list before leaving it.
        serverUrl?.let { settings.rememberHost(settings.hostLabel.value ?: defaultHostLabel(), it) }
        settings.setHostLabel(label ?: settings.savedHosts.value.firstOrNull { Settings.hostKey(it.second) == Settings.hostKey(url) }?.first)
        serverUrl = url
        serverUrl?.let { settings.rememberHost(settings.hostLabel.value ?: defaultHostLabel(), it) }
    }

    /** Save and switch to a server, optionally attaching a per-server SSH key and reusing a warm tested tunnel. */
    @Synchronized fun activateServer(
        url: String,
        label: String?,
        sshKeyId: String? = null,
        applySshKey: Boolean = false,
        warmSshTunnel: SshTunnel? = null,
    ) {
        val normalized = RexControl.normalizeBase(url)
        serverUrl?.let { prev ->
            if (Settings.hostKey(prev) != Settings.hostKey(normalized)) {
                settings.rememberHost(settings.hostLabel.value ?: defaultHostLabelFor(prev), prev)
            }
        }
        val effectiveLabel = label?.trim()?.ifBlank { null }
            ?: settings.savedHosts.value.firstOrNull { Settings.hostKey(it.second) == Settings.hostKey(normalized) }?.first
            ?: defaultHostLabelFor(normalized)

        _hub.value?.stop()
        _hub.value = null
        reconcileJob?.cancel()
        notifier.cancelAllWorking()

        if (applySshKey && SshEndpoint.isSsh(normalized)) {
            sshKeys.setServerKey(normalized, sshKeyId)
        }
        if (warmSshTunnel != null) {
            SshTunnelPool.adopt(warmSshTunnel, sshKeys.authProvider())
        }

        settings.setHostLabel(effectiveLabel)
        settings.rememberHost(effectiveLabel, normalized)
        prefs.edit().putString("server", normalized).apply()
        if (holds > 0) ensureHub()
    }

    /** Save a new server and its optional per-server SSH key without switching away from the active server. */
    @Synchronized fun saveServer(url: String, label: String?, sshKeyId: String?) {
        val normalized = RexControl.normalizeBase(url)
        val effectiveLabel = label?.trim()?.ifBlank { null } ?: defaultHostLabelFor(normalized)
        settings.rememberHost(effectiveLabel, normalized)
        if (SshEndpoint.isSsh(normalized)) {
            sshKeys.setServerKey(normalized, sshKeyId)
        }
    }

    /** Update an existing saved server's label, address, and attached SSH key (reconnecting if needed). */
    @Synchronized fun saveEditedServer(
        oldUrl: String,
        newUrl: String,
        newLabel: String?,
        sshKeyId: String?,
        warmSshTunnel: SshTunnel? = null,
        switchToServer: Boolean = false,
    ) {
        val oldNorm = RexControl.normalizeBase(oldUrl)
        val newNorm = RexControl.normalizeBase(newUrl)
        val wasCurrent = serverUrl?.let { Settings.hostKey(it) == Settings.hostKey(oldNorm) } == true
        val finalLabel = newLabel?.trim()?.ifBlank { null } ?: defaultHostLabelFor(newNorm)
        val oldEffectiveKey = if (SshEndpoint.isSsh(oldNorm)) sshKeys.effectiveKey(oldNorm)?.id else null
        val urlChanged = Settings.hostKey(oldNorm) != Settings.hostKey(newNorm)

        settings.updateHost(oldNorm, finalLabel, newNorm)

        if (urlChanged && SshEndpoint.isSsh(oldNorm)) {
            sshKeys.clearServerKey(oldNorm)
            SshTunnelPool.close(oldNorm)
        }
        if (SshEndpoint.isSsh(newNorm)) {
            sshKeys.setServerKey(newNorm, sshKeyId)
        }

        if (wasCurrent || switchToServer) {
            val newEffectiveKey = if (SshEndpoint.isSsh(newNorm)) sshKeys.effectiveKey(newNorm)?.id else null
            val keyChanged = SshEndpoint.isSsh(newNorm) && (oldEffectiveKey != newEffectiveKey)
            val failedNow = _hub.value?.state?.value is ConnState.Failed
            if (wasCurrent && !urlChanged && !keyChanged && !failedNow && warmSshTunnel == null) {
                settings.setHostLabel(finalLabel)
            } else {
                if (!wasCurrent) {
                    serverUrl?.let { prev ->
                        settings.rememberHost(settings.hostLabel.value ?: defaultHostLabelFor(prev), prev)
                    }
                }
                _hub.value?.stop()
                _hub.value = null
                reconcileJob?.cancel()
                notifier.cancelAllWorking()
                if (warmSshTunnel != null) {
                    SshTunnelPool.adopt(warmSshTunnel, sshKeys.authProvider())
                }
                settings.setHostLabel(finalLabel)
                prefs.edit().putString("server", newNorm).apply()
                if (holds > 0) ensureHub()
            }
        } else {
            warmSshTunnel?.close()
        }
    }

    /** Attach (or clear to default) the SSH key for a specific server, reconnecting if it is active and changed. */
    @Synchronized fun attachSshKeyToServer(url: String, keyId: String?) {
        val normalized = RexControl.normalizeBase(url)
        val prevEffective = sshKeys.effectiveKey(normalized)?.id
        sshKeys.setServerKey(normalized, keyId)
        val newEffective = sshKeys.effectiveKey(normalized)?.id
        val isCurrent = serverUrl?.let { Settings.hostKey(it) == Settings.hostKey(normalized) } == true
        if (isCurrent && (prevEffective != newEffective || _hub.value?.state?.value is ConnState.Failed)) {
            reconnectCurrentServer()
        }
    }

    /** Update the global default fallback SSH key and reconnect if the active server relies on it. */
    @Synchronized fun setDefaultSshKey(keyId: String) {
        val cur = serverUrl
        val prevEffective = cur?.takeIf(SshEndpoint::isSsh)?.let { sshKeys.effectiveKey(it)?.id }
        sshKeys.setDefaultKey(keyId)
        val newEffective = cur?.takeIf(SshEndpoint::isSsh)?.let { sshKeys.effectiveKey(it)?.id }
        if (cur != null && prevEffective != newEffective) {
            reconnectCurrentServer()
        }
    }

    /** Delete an SSH key, clean up server assignments, and reconnect if the active server was affected. */
    @Synchronized fun deleteSshKey(keyId: String) {
        val cur = serverUrl
        val prevEffective = cur?.takeIf(SshEndpoint::isSsh)?.let { sshKeys.effectiveKey(it)?.id }
        sshKeys.deleteKey(keyId)
        val newEffective = cur?.takeIf(SshEndpoint::isSsh)?.let { sshKeys.effectiveKey(it)?.id }
        if (cur != null && prevEffective != newEffective) {
            reconnectCurrentServer()
        }
    }

    /** Remove a saved host along with any per-server SSH key binding and pooled tunnel. */
    @Synchronized fun forgetServer(url: String) {
        settings.forgetHost(url)
        if (SshEndpoint.isSsh(url)) {
            sshKeys.clearServerKey(url)
            SshTunnelPool.close(url)
        }
    }

    /** Tear down and recreate the current RexHub connection (and its SSH tunnel if applicable). */
    @Synchronized fun reconnectCurrentServer() {
        val url = serverUrl ?: return
        _hub.value?.stop()
        _hub.value = null
        reconcileJob?.cancel()
        notifier.cancelAllWorking()
        if (SshEndpoint.isSsh(url)) SshTunnelPool.close(url)
        if (holds > 0) ensureHub()
    }

    /** Known hosts: ones this phone has used, plus the connected server's own hosts list. */
    fun knownHosts(fromServer: List<Pair<String, String>>): List<Pair<String, String>> {
        val cur = serverUrl?.let { (settings.hostLabel.value ?: defaultHostLabel()) to it }
        val hidden = settings.hiddenHosts.value
        return (listOfNotNull(cur) + settings.savedHosts.value + fromServer.filter { Settings.hostKey(it.second) !in hidden })
            .distinctBy { Settings.hostKey(it.second) }
    }

    /** A readable default name for the current server: its Tailscale device name or SSH hostname. */
    fun defaultHostLabel(): String = defaultHostLabelFor(serverUrl)

    /** A readable default name for any server address: its Tailscale device name or SSH hostname. */
    fun defaultHostLabelFor(raw: String?): String {
        if (raw.isNullOrBlank()) return "Rex"
        SshEndpoint.parse(raw)?.let { return it.host.substringBefore('.') }
        return raw.removePrefix("https://").removePrefix("wss://").removePrefix("http://").removePrefix("ws://")
            .substringBefore('/').substringBefore(':').substringBefore('.').removeSuffix("-rex").ifBlank { "Rex" }
    }

    @Synchronized fun acquire(): RexHub? {
        holds++
        return ensureHub()
    }

    @Synchronized fun release() {
        holds = (holds - 1).coerceAtLeast(0)
        if (holds == 0) {
            val h = _hub.value ?: return
            // Close chat helpers on the Mac while the connection still works, then drop it (unless
            // the app came back meanwhile).
            scope.launch {
                kotlinx.coroutines.withTimeoutOrNull(3_000) { dev.jwise.rhubarb.agent.ChatFollowers.closeAll(h) }
                synchronized(this@RexApp) {
                    if (holds == 0 && _hub.value === h) {
                        h.stop(); _hub.value = null; reconcileJob?.cancel(); notifier.cancelAllWorking()
                        SshTunnelPool.closeAll()
                    }
                }
            }
        }
    }

    @Synchronized private fun ensureHub(): RexHub? {
        _hub.value?.let { return it }
        val url = serverUrl ?: return null
        val h = RexHub(RexControl.normalizeBase(url), scope, "Rhubarb", { settings.deviceLabel.value }) { sid, bid, name, payload, hub ->
            notifier.onBlockEvent(sid, bid, name, payload, hub)
        }
        h.start()
        // Keep "working" notifications honest when panes close or stop without a status event.
        reconcileJob?.cancel()
        reconcileJob = scope.launch { kotlinx.coroutines.flow.combine(h.sessions, h.live) { _, _ -> }.collect { notifier.reconcileWorking(h) } }
        _hub.value = h
        return h
    }

    companion object {
        lateinit var instance: RexApp
            private set
    }
}
