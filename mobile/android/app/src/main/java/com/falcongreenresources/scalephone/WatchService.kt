package com.falcongreenresources.scalephone

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Keeps the link to the PC for as long as the phone is on Wi-Fi, and only
 * then, from boot on: the truck alert must come with the app closed and the
 * phone in a pocket. A foreground service, so Android leaves it running; its
 * notification is the quietest Android allows.
 */
class WatchService : Service(), LinkHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var linkJob: Job? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Notifier.channels(this)
        val notification = Notifier.watching(this, Live.state.value)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(Notifier.WATCHING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(Notifier.WATCHING_ID, notification)
        }
        scope.launch {
            Live.state.collect { state ->
                getSystemService(NotificationManager::class.java).notify(Notifier.WATCHING_ID, Notifier.watching(this@WatchService, state))
            }
        }
        watchWifi()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        callback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        scope.cancel()
        super.onDestroy()
    }

    /**
     * The link runs on the Wi-Fi network itself, so it never goes out over
     * mobile data, and on Wi-Fi without internet too (the yard's often has none).
     */
    private fun watchWifi() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Live.wifi.value = network
            }

            override fun onLost(network: Network) {
                if (Live.wifi.value == network) Live.wifi.value = null
            }
        }
        callback = cb
        Live.wifi.value = null
        Live.state.value = LinkState.NoWifi
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, cb)
        scope.launch {
            Live.wifi.collectLatest { network ->
                Live.camera.value = null
                if (network == null) {
                    Live.status.value = null
                    Live.state.value = if (Store.pcs().isEmpty()) LinkState.NotPaired else LinkState.NoWifi
                    return@collectLatest
                }
                Link(this@WatchService).run()
            }
        }
    }

    // --- LinkHost ---

    override fun pcs() = Store.pcs()
    override fun choices() = Store.choices
    override val version: StateFlow<Int> get() = Store.version
    override val visible: StateFlow<Boolean> get() = Live.visible
    override var lastPc: String
        get() = Store.lastPc
        set(value) { Store.lastPc = value }

    override fun connect(host: String, port: Int): Socket {
        val network = Live.wifi.value ?: throw IllegalStateException("not on Wi-Fi")
        val socket = network.socketFactory.createSocket()
        try {
            socket.connect(InetSocketAddress(host, port), Link.CONNECT_TIMEOUT_MS)
        } catch (e: Exception) {
            socket.close()
            throw e
        }
        return socket
    }

    override fun state(state: LinkState) {
        Live.state.value = state
    }

    override fun welcomed(pc: Pc, name: String, hosts: List<String>, host: String, pictures: Int?) {
        Store.updatePc(pc.token, name, hosts, host)
        Live.camera.value = pictures?.let { CameraAccess(Live.wifi.value, "http://$host:$it", pc.token) }
    }

    override fun status(status: JSONObject?) {
        Live.status.value = status
    }

    override fun alert(pc: Pc, pcName: String, alert: JSONObject, at: Long) {
        val r = Received(
            at = at,
            pc = Live.state.value.let { if (it is LinkState.Connected) it.pc else pcName },
            ruleId = alert.optString("ruleId"),
            title = alert.optString("name").ifBlank { "Scale alert" },
            message = alert.optString("message"),
        )
        // Too old to run out for: it waited while the phone was off the network.
        val stale = System.currentTimeMillis() - at > STALE_MS
        if (r.loud && !stale) Alarm.ring(this)
        Store.addReceived(r)
        val id = Notifier.alert(this, r)
        synchronized(shown) {
            shown[r.at] = id to r
            while (shown.size > 20) shown.remove(shown.keys.first())
        }
        val access = Live.camera.value ?: return
        scope.launch(Dispatchers.IO) {
            val jpeg = fetchSnapshot(access) ?: return@launch
            val file = Store.pictureFile(r.at)
            runCatching { file.writeBytes(jpeg) }.onSuccess { Store.setPicture(r.at, file.path) }
            // Weighed already (a slow picture): that notification is the newer one.
            if (synchronized(shown) { shown[r.at]?.second?.message } != r.message) return@launch
            decodeJpeg(jpeg)?.let { Notifier.withPicture(this@WatchService, r, id, it) }
        }
    }

    /** Truck alerts shown, by when they went off: the notification, to rewrite with the weight. */
    private val shown = LinkedHashMap<Long, Pair<Int, Received>>()

    override fun update(pc: Pc, alertAt: Long, message: String) {
        val (id, alerted) = synchronized(shown) { shown[alertAt] } ?: run {
            // Shown before the app restarted: the list on the home screen still gets the weight.
            Store.weighed(alertAt, message, null)
            return
        }
        val r = alerted.copy(message = message)
        synchronized(shown) { shown[alertAt] = id to r }
        Store.weighed(alertAt, message, null)
        // The truck has stopped: a better picture of it than the one as it rolled on.
        scope.launch(Dispatchers.IO) {
            val jpeg = Live.camera.value?.let { fetchSnapshot(it) }
            val picture = jpeg?.let { decodeJpeg(it) }
            if (jpeg != null) {
                val file = Store.pictureFile(System.currentTimeMillis())
                runCatching { file.writeBytes(jpeg) }.onSuccess { Store.weighed(alertAt, message, file.path) }
            }
            val fallback = Store.received.value.firstOrNull { it.at == alertAt }?.picture?.let { p ->
                runCatching { java.io.File(p).readBytes() }.getOrNull()?.let { decodeJpeg(it) }
            }
            Notifier.rewrite(this@WatchService, r, id, picture ?: fallback)
        }
    }

    override fun refused(pc: Pc, message: String) {
        Store.removePc(pc.name)
        Notifier.refused(this, pc.name)
    }

    override fun log(message: String) {
        Log.i("FalconScale", message)
    }

    companion object {
        /** An alert older than this, when it finally comes, is listed but does not ring. */
        private const val STALE_MS = 2 * 60_000L

        fun start(context: Context) {
            context.startForegroundService(Intent(context, WatchService::class.java))
        }
    }
}
