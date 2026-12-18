package com.falcongreenresources.scalephone

import android.net.Network
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/** Where the link to the PCs stands, for the screen and the ongoing notification. */
sealed class LinkState {
    /** No PC paired yet. */
    data object NotPaired : LinkState()
    /** Not on Wi-Fi: no PC can be reached, and none is tried. */
    data object NoWifi : LinkState()
    data object Connecting : LinkState()
    data class Connected(val pc: String, val version: String) : LinkState()
    /** On Wi-Fi, but no paired PC answered: another network, or the app closed on every PC. */
    data class Unreachable(val tried: List<String>) : LinkState()
    /** A PC turned the phone away (removed from its Phones tab). */
    data class Refused(val pc: String, val message: String) : LinkState()

    val summary: String
        get() = when (this) {
            NotPaired -> "Not paired with a PC yet"
            NoWifi -> "Not on Wi-Fi: no alerts until you are back on the office network"
            Connecting -> "Connecting…"
            is Connected -> "Watching the scale through $pc"
            is Unreachable -> "Can't reach ${tried.joinToString(" or ")}: not on the office network, or the app is closed there"
            is Refused -> "$pc: $message"
        }
}

/** The way to the camera, while connected: the PC's picture server, over Wi-Fi. */
data class CameraAccess(val network: Network?, val base: String, val token: String)

/** What the service knows now, shared with the screen (same process). */
object Live {
    val state = MutableStateFlow<LinkState>(LinkState.Connecting)
    /** The scale's status as the PC sends it; null with none yet, or no scale on that PC. */
    val status = MutableStateFlow<JSONObject?>(null)
    val camera = MutableStateFlow<CameraAccess?>(null)
    /** The Wi-Fi network, while there is one. */
    val wifi = MutableStateFlow<Network?>(null)
    /** The app is on screen: the PC sends the weight as it changes. */
    val visible = MutableStateFlow(false)
}
