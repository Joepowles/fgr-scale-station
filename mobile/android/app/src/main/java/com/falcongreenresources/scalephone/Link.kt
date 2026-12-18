package com.falcongreenresources.scalephone

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.coroutines.coroutineContext

/** What the link needs from the app: the service in the app, a fake in tests. */
interface LinkHost {
    fun pcs(): List<Pc>
    fun choices(): AlertChoices
    /** Goes up when the PCs or the choices change. */
    val version: StateFlow<Int>
    /** The app is on screen: it wants the weight as it changes. */
    val visible: StateFlow<Boolean>
    /** A socket to `host`, over Wi-Fi; throws when it cannot connect in time. */
    fun connect(host: String, port: Int): Socket
    fun state(state: LinkState)
    fun welcomed(pc: Pc, name: String, hosts: List<String>, host: String, pictures: Int?)
    fun status(status: JSONObject?)
    fun alert(pc: Pc, pcName: String, alert: JSONObject, at: Long)
    /** The truck of the alert given at [alertAt] has settled: [message] is its weight now. */
    fun update(pc: Pc, alertAt: Long, message: String) {}
    /** The PC no longer knows this phone. */
    fun refused(pc: Pc, message: String)
    /** The PC last connected to, tried first next time. */
    var lastPc: String
    fun log(message: String) {}
}

/**
 * The phone's end of the link to its PCs (rust/src-tauri/src/phones.rs has
 * the protocol). Connected to one PC at a time, the last one that answered
 * first: every PC with the app open reads the whole scale, so one will do.
 * Run it while on Wi-Fi; cancel it when the Wi-Fi goes.
 */
class Link(private val host: LinkHost) {
    /** Alerts already given, so one sent again (its ack was lost) is not given twice. */
    private val seen = LinkedHashSet<String>()

    suspend fun run() {
        var wait = RETRY_FIRST_MS
        while (coroutineContext.isActive) {
            val version = host.version.value
            val pcs = host.pcs()
            if (pcs.isEmpty()) {
                host.state(LinkState.NotPaired)
                host.version.first { it != version }
                continue
            }
            host.state(LinkState.Connecting)
            var reached = false
            for (pc in pcs.sortedBy { it.name != host.lastPc }) {
                val socket = open(pc) ?: continue
                reached = true
                wait = RETRY_FIRST_MS
                val gone = try {
                    session(pc, socket)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Whatever went wrong, the watching goes on.
                    host.log("${pc.name}: ${e.message}")
                    runCatching { socket.close() }
                    false
                }
                if (gone) break
            }
            if (!reached) {
                host.state(LinkState.Unreachable(pcs.map { it.name }))
            }
            // A change (a PC paired, removed) tries again at once.
            withTimeoutOrNull(wait) { host.version.first { it != version } }
            wait = (wait * 2).coerceAtMost(RETRY_MAX_MS)
        }
    }

    private suspend fun open(pc: Pc): Socket? = withContext(Dispatchers.IO) {
        for (address in pc.hosts) {
            try {
                return@withContext host.connect(address, pc.port)
            } catch (e: Exception) {
                host.log("${pc.name} at $address: ${e.message}")
            }
        }
        null
    }

    /**
     * One connection, until it drops. True when the PC turned the phone away
     * or the link was up for a while (try the same PC again first), false when
     * it failed at once (try the next PC).
     */
    private suspend fun session(pc: Pc, socket: Socket): Boolean = coroutineScope {
        val address = socket.inetAddress.hostAddress ?: ""
        socket.soTimeout = READ_TIMEOUT_MS
        socket.tcpNoDelay = true
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
        val out = Channel<String>(64)
        var welcomed = false

        // Cancelling the session closes the socket, which ends the blocking read.
        val closer = launch { try { awaitCancellation() } finally { runCatching { socket.close() } } }
        val writing = launch(Dispatchers.IO) {
            try {
                for (line in out) {
                    writer.write(line)
                    writer.write("\n")
                    writer.flush()
                }
            } catch (e: java.io.IOException) {
                // The link is gone: closing ends the read below, and the session.
                runCatching { socket.close() }
            }
        }
        out.send(JSONObject().put("type", "hello").put("token", pc.token).put("alerts", host.choices().toPcRules()).toString())
        out.send(statuses(host.visible.value))
        val watching = launch {
            launch { host.visible.drop(1).collect { out.send(statuses(it)) } }
            launch {
                var seenVersion = host.version.value
                host.version.collect { v ->
                    if (v != seenVersion) {
                        seenVersion = v
                        if (host.pcs().none { it.token == pc.token }) {
                            // Forgotten on this phone: hang up.
                            runCatching { socket.close() }
                        } else {
                            out.send(JSONObject().put("type", "alerts").put("alerts", host.choices().toPcRules()).toString())
                        }
                    }
                }
            }
        }

        var refused = false
        var lastPing = System.currentTimeMillis()
        try {
            while (true) {
                val text = try {
                    withContext(Dispatchers.IO) { reader.readLine() }
                } catch (e: SocketTimeoutException) {
                    host.log("${pc.name}: silent for ${READ_TIMEOUT_MS / 1000} s")
                    null
                } catch (e: Exception) {
                    null
                } ?: break
                val message = runCatching { JSONObject(text) }.getOrNull() ?: continue
                when (message.optString("type")) {
                    "welcome" -> {
                        welcomed = true
                        val name = message.optString("pc").ifBlank { pc.name }
                        host.lastPc = name
                        host.welcomed(pc, name, message.optJSONArray("hosts").strings(), address,
                            if (message.isNull("pictures")) null else message.optInt("pictures"))
                        host.state(LinkState.Connected(name, message.optString("version")))
                        host.status(message.optJSONObject("status"))
                    }
                    "status" -> host.status(message.optJSONObject("status"))
                    "alert" -> {
                        val id = message.optLong("id")
                        out.send(JSONObject().put("type", "ack").put("id", id).toString())
                        val at = message.optLong("at", System.currentTimeMillis())
                        // A PC that restarted counts from 1 again: its id and time together are the alert.
                        if (seen.add("${pc.token}/$id/$at")) {
                            while (seen.size > 200) seen.remove(seen.first())
                            message.optJSONObject("alert")?.let { host.alert(pc, pc.name, it, at) }
                        }
                    }
                    "update" -> {
                        val id = message.optLong("id")
                        out.send(JSONObject().put("type", "ack").put("id", id).toString())
                        val at = message.optLong("at")
                        if (seen.add("${pc.token}/$id/$at")) {
                            while (seen.size > 200) seen.remove(seen.first())
                            host.update(pc, message.optLong("alertAt"), message.optString("message"))
                        }
                    }
                    "error" -> {
                        val said = message.optString("message")
                        if (said.contains("not paired", ignoreCase = true)) {
                            refused = true
                            host.refused(pc, said)
                            host.state(LinkState.Refused(pc.name, said))
                        }
                    }
                }
                // Ping on what comes in: the PC sends at least every 15 s, so
                // this needs no timer of its own to wake the phone.
                val now = System.currentTimeMillis()
                if (now - lastPing >= PING_EVERY_MS) {
                    lastPing = now
                    out.send("""{"type":"ping"}""")
                }
            }
        } finally {
            watching.cancel()
            out.close()
            writing.cancel()
            closer.cancel()
            runCatching { socket.close() }
            host.status(null)
        }
        refused || welcomed
    }

    private fun statuses(on: Boolean) = JSONObject().put("type", "statuses").put("on", on).toString()

    companion object {
        const val CONNECT_TIMEOUT_MS = 3_000
        /** The PC sends at least every 15 s; quiet for longer, it is gone. */
        const val READ_TIMEOUT_MS = 40_000
        const val PING_EVERY_MS = 10_000L
        const val RETRY_FIRST_MS = 2_000L
        const val RETRY_MAX_MS = 30_000L
    }
}
