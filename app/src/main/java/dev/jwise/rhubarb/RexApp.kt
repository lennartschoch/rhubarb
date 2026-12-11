package dev.jwise.rhubarb

import android.app.Application
import android.content.Context
import dev.jwise.rhubarb.rex.RexControl
import dev.jwise.rhubarb.rex.RexHub
import dev.jwise.rhubarb.service.Notifier
import dev.jwise.rhubarb.ssh.SshAuthProvider
import dev.jwise.rhubarb.ssh.SshEndpoint
import dev.jwise.rhubarb.ssh.SshKeyStore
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
        RexControl.sshAuthProvider = object : SshAuthProvider {
            override fun configureIdentities(jsch: com.jcraft.jsch.JSch) = sshKeys.attachIdentity(jsch)
            override fun pinnedFingerprint(hostKeyId: String): String? = sshKeys.pinnedHostKey(hostKeyId)?.fingerprint
        }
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

    /** Known hosts: ones this phone has used, plus the connected server's own hosts list. */
    fun knownHosts(fromServer: List<Pair<String, String>>): List<Pair<String, String>> {
        val cur = serverUrl?.let { (settings.hostLabel.value ?: defaultHostLabel()) to it }
        val hidden = settings.hiddenHosts.value
        return (listOfNotNull(cur) + settings.savedHosts.value + fromServer.filter { Settings.hostKey(it.second) !in hidden })
            .distinctBy { Settings.hostKey(it.second) }
    }

    /** A readable default name for the server: its Tailscale device name or SSH hostname. */
    fun defaultHostLabel(): String {
        val raw = serverUrl ?: return "Rex"
        SshEndpoint.parse(raw)?.let { return it.host.substringBefore('.') }
        return raw.removePrefix("https://").removePrefix("wss://").substringBefore('.').removeSuffix("-rex")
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
