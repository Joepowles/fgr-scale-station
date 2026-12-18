package com.falcongreenresources.scalephone

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import java.io.File

/** A vibration the truck alert can have: on and off times, in ms. */
data class Buzz(val id: String, val name: String, val timings: LongArray) {
    val millis get() = timings.sum()

    companion object {
        val all = listOf(
            // Two long, three short: like nothing else the phone does.
            Buzz("horn", "Truck horn  —  — · · ·", longArrayOf(0, 700, 200, 700, 250, 150, 120, 150, 120, 150)),
            Buzz("knock", "Knock knock  ·· ··", longArrayOf(0, 120, 90, 120, 450, 120, 90, 120)),
            Buzz("sos", "SOS  · · · — — — · · ·", longArrayOf(0, 150, 100, 150, 100, 150, 250, 450, 120, 450, 120, 450, 250, 150, 100, 150, 100, 150)),
            Buzz("rapid", "Rapid  ··········", LongArray(21) { if (it == 0) 0 else 70 }),
            Buzz("long", "One long  ———", longArrayOf(0, 1600)),
        )

        fun byId(id: String) = all.firstOrNull { it.id == id } ?: all[0]
    }
}

/** A sound the truck alert can play. */
data class Tone(val id: String, val name: String, val raw: Int?) {
    companion object {
        const val NONE = "none"
        /** A sound from the phone, chosen with the system picker: "uri:content://…". */
        const val PHONE_PREFIX = "uri:"

        val all = listOf(
            Tone("horn", "Air horn", R.raw.alert_horn),
            Tone("beeper", "Reversing beeper", R.raw.alert_beeper),
            Tone("bell", "Bell", R.raw.alert_bell),
            Tone(NONE, "No sound (buzz only)", null),
        )
    }
}

/** How the truck alert gets your attention. */
data class AlarmStyle(
    val buzz: String = "horn",
    /** A Tone id, or PHONE_PREFIX + a sound's URI. */
    val tone: String = "horn",
    /** Ring and buzz through silent mode and Do Not Disturb, as an alarm. */
    val throughSilent: Boolean = false,
    /** "once", "three" or "until" (until tapped, at most a minute). */
    val repeat: String = "until",
)

/**
 * Everything the app keeps, in one SharedPreferences file. Changes are
 * published on [version] so the connection can pick them up.
 */
object Store {
    private lateinit var prefs: SharedPreferences
    private lateinit var dir: File

    private val _version = MutableStateFlow(0)
    /** Goes up whenever the paired PCs or the alert choices change. */
    val version: StateFlow<Int> = _version

    private val _received = MutableStateFlow<List<Received>>(emptyList())
    val received: StateFlow<List<Received>> = _received

    private const val KEEP_RECEIVED = 40

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.getSharedPreferences("falcon", Context.MODE_PRIVATE)
        dir = File(context.filesDir, "alerts").apply { mkdirs() }
        _received.value = runCatching {
            JSONArray(prefs.getString("received", "[]")).let { a -> (0 until a.length()).map { Received.fromJson(a.getJSONObject(it)) } }
        }.getOrDefault(emptyList())
    }

    private fun changed() {
        _version.value += 1
    }

    // --- PCs ---

    fun pcs(): List<Pc> = runCatching {
        JSONArray(prefs.getString("pcs", "[]")).let { a -> (0 until a.length()).map { Pc.fromJson(a.getJSONObject(it)) } }
    }.getOrDefault(emptyList())

    private fun savePcs(list: List<Pc>) {
        prefs.edit().putString("pcs", JSONArray(list.map { it.toJson() }).toString()).apply()
        changed()
    }

    /** A PC paired (again): replaces the one of the same name. */
    fun addPc(pc: Pc) = savePcs(listOf(pc) + pcs().filter { it.name != pc.name })

    fun removePc(name: String) = savePcs(pcs().filter { it.name != name })

    /** What the PC said of itself when it welcomed the phone; no change, no save. */
    fun updatePc(token: String, name: String, hosts: List<String>, firstHost: String) {
        val list = pcs()
        val pc = list.firstOrNull { it.token == token } ?: return
        val newHosts = (listOf(firstHost) + hosts + pc.hosts).distinct()
        val updated = pc.copy(name = name.ifBlank { pc.name }, hosts = newHosts)
        if (updated == pc) return
        // Not changed(): the PC is the same and the link is up; only where to look first moved.
        prefs.edit().putString("pcs", JSONArray(list.map { if (it.token == token) updated else it }.map { it.toJson() }).toString()).apply()
    }

    /** The PC last connected to: tried first. */
    var lastPc: String
        get() = prefs.getString("lastPc", "") ?: ""
        set(value) = prefs.edit().putString("lastPc", value).apply()

    // --- Alerts ---

    var choices: AlertChoices
        get() = AlertChoices(
            arrival = prefs.getBoolean("arrival", true),
            arrivalWeight = prefs.getInt("arrivalWeight", 1000),
            weighed = prefs.getBoolean("weighed", false),
            scaleOffline = prefs.getBoolean("scaleOffline", false),
        )
        set(value) {
            prefs.edit()
                .putBoolean("arrival", value.arrival)
                .putInt("arrivalWeight", value.arrivalWeight)
                .putBoolean("weighed", value.weighed)
                .putBoolean("scaleOffline", value.scaleOffline)
                .apply()
            changed()
        }

    var style: AlarmStyle
        get() = AlarmStyle(
            buzz = prefs.getString("buzz", "horn") ?: "horn",
            tone = prefs.getString("tone", "horn") ?: "horn",
            throughSilent = prefs.getBoolean("throughSilent", false),
            repeat = prefs.getString("repeat", "until") ?: "until",
        )
        set(value) {
            prefs.edit()
                .putString("buzz", value.buzz)
                .putString("tone", value.tone)
                .putBoolean("throughSilent", value.throughSilent)
                .putString("repeat", value.repeat)
                .apply()
            // Not changed(): the PC does not care how the phone rings.
        }

    // --- Alerts received ---

    fun pictureFile(at: Long) = File(dir, "$at.jpg")

    fun addReceived(r: Received) {
        val list = (listOf(r) + _received.value).take(KEEP_RECEIVED)
        // Pictures of alerts no longer listed go too.
        val keep = list.mapNotNull { it.picture }.toSet()
        dir.listFiles()?.filter { it.path !in keep && it.name.endsWith(".jpg") && it.lastModified() < System.currentTimeMillis() - 60_000 }?.forEach { it.delete() }
        saveReceived(list)
    }

    fun setPicture(at: Long, path: String) =
        saveReceived(_received.value.map { if (it.at == at && it.picture == null) it.copy(picture = path) else it })

    /** The alert given at [at], its truck weighed: the weight it settled at, and a picture of it. */
    fun weighed(at: Long, message: String, picture: String?) =
        saveReceived(_received.value.map { if (it.at == at) it.copy(message = message, picture = picture ?: it.picture) else it })

    fun clearReceived() {
        dir.listFiles()?.forEach { it.delete() }
        saveReceived(emptyList())
    }

    private fun saveReceived(list: List<Received>) {
        _received.value = list
        prefs.edit().putString("received", JSONArray(list.map { it.toJson() }).toString()).apply()
    }
}
