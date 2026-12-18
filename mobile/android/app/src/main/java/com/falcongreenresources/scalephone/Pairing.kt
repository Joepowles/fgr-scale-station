package com.falcongreenresources.scalephone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket

/**
 * Pairs with a PC: the six-digit code from its Phones tab, given once, for a
 * token kept for good. Tries each address the PC gave in turn.
 *
 * [connect] opens a socket (over Wi-Fi in the app). The PC it paired with,
 * or throws with a message for the person pairing.
 */
suspend fun pairWith(link: PairLink, device: String, connect: (String, Int) -> Socket): Pc = withContext(Dispatchers.IO) {
    if (link.hosts.isEmpty()) throw PairingFailed("Enter the PC's address, shown under the code on its Phones tab.")
    var lastError = "Couldn't reach the PC."
    for (host in link.hosts) {
        val socket = try {
            connect(host, link.port)
        } catch (e: Exception) {
            lastError = "Couldn't reach ${link.pc.ifBlank { "the PC" }} at $host. Is this phone on the same network, and the app open there with \"Let phones connect\" on?"
            continue
        }
        socket.use {
            it.soTimeout = 10_000
            val writer = OutputStreamWriter(it.getOutputStream(), Charsets.UTF_8)
            val reader = BufferedReader(InputStreamReader(it.getInputStream(), Charsets.UTF_8))
            writer.write(JSONObject().put("type", "pair").put("code", link.code).put("device", device).put("platform", "android").toString() + "\n")
            writer.flush()
            var phoneId: String? = null
            var token: String? = null
            while (true) {
                val line = reader.readLine() ?: throw PairingFailed("The PC hung up before pairing finished.")
                val m = JSONObject(line)
                when (m.optString("type")) {
                    "paired" -> {
                        phoneId = m.optString("phone")
                        token = m.optString("token")
                    }
                    "welcome" -> {
                        if (token.isNullOrEmpty()) throw PairingFailed("The PC did not give this phone a token.")
                        val hosts = (listOf(host) + m.optJSONArray("hosts").strings() + link.hosts).distinct()
                        return@withContext Pc(
                            phoneId = phoneId.orEmpty(),
                            name = m.optString("pc").ifBlank { link.pc.ifBlank { host } },
                            hosts = hosts,
                            port = link.port,
                            token = token,
                        )
                    }
                    "error" -> throw PairingFailed(m.optString("message").ifBlank { "The PC refused the code." })
                }
            }
        }
    }
    throw PairingFailed(lastError)
}

class PairingFailed(message: String) : Exception(message)
