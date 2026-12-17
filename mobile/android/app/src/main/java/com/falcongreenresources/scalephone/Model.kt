package com.falcongreenresources.scalephone

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/**
 * A PC this phone is paired with: where to find it on the office network,
 * and the token it gave the phone (the PC keeps only its hash).
 */
data class Pc(
    /** The phone's id on that PC. */
    val phoneId: String,
    val name: String,
    val hosts: List<String>,
    val port: Int,
    val token: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("phoneId", phoneId)
        .put("name", name)
        .put("hosts", JSONArray(hosts))
        .put("port", port)
        .put("token", token)

    companion object {
        fun fromJson(o: JSONObject) = Pc(
            phoneId = o.optString("phoneId"),
            name = o.optString("name"),
            hosts = o.optJSONArray("hosts").strings(),
            port = o.optInt("port", PHONE_PORT),
            token = o.optString("token"),
        )
    }
}

const val PHONE_PORT = 47952

fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }

/** What the QR code on the PC's Phones tab says. */
data class PairLink(val pc: String, val hosts: List<String>, val port: Int, val code: String) {
    companion object {
        /** falconscale://pair?pc=OFFICE-1&hosts=192.168.1.20,10.0.0.5&port=47952&code=004213 */
        fun parse(text: String): PairLink? {
            val uri = runCatching { URI(text.trim()) }.getOrNull() ?: return null
            if (uri.scheme != "falconscale" || uri.host != "pair") return null
            val query = (uri.rawQuery ?: "").split('&').mapNotNull {
                val at = it.indexOf('=')
                if (at < 0) null else it.substring(0, at) to URLDecoder.decode(it.substring(at + 1), "UTF-8")
            }.toMap()
            val code = query["code"]?.filter(Char::isDigit) ?: return null
            if (code.length != 6) return null
            return PairLink(
                pc = query["pc"].orEmpty(),
                hosts = query["hosts"].orEmpty().split(',').map(String::trim).filter(String::isNotEmpty),
                port = query["port"]?.toIntOrNull() ?: PHONE_PORT,
                code = code,
            )
        }
    }
}

/** The alerts this phone asks its PC for. */
data class AlertChoices(
    /** A truck pulls onto the scale: the loud alert. */
    val arrival: Boolean = true,
    /** The weight that counts as a truck, in the scale's unit. */
    val arrivalWeight: Int = 1000,
    /** A truck is weighed (the scale settled): an ordinary notification. */
    val weighed: Boolean = false,
    /** The scale stops sending readings: an ordinary notification. */
    val scaleOffline: Boolean = false,
) {
    /** The Alerts tab's shape, as the PC runs it for this phone. */
    fun toPcRules(): JSONObject {
        fun rule(id: String, name: String, on: Boolean, kind: String) =
            JSONObject().put("id", id).put("name", name).put("enabled", on).put("kind", kind)
                .put("sound", "none").put("banner", false).put("notify", false)
        val rules = JSONArray()
            // Fires the moment the weight goes over, not when it settles; it
            // goes again only once the scale is back under by 10%.
            .put(rule(RULE_ARRIVAL, "Truck on the scale", arrival, "weightAbove")
                .put("threshold", arrivalWeight).put("cooldownSeconds", 5))
            .put(rule(RULE_WEIGHED, "Truck weighed", weighed, "weighed")
                .put("threshold", 0).put("cooldownSeconds", 0))
            .put(rule(RULE_OFFLINE, "Scale not sending", scaleOffline, "scaleOffline")
                .put("seconds", 60).put("cooldownSeconds", 600))
        return JSONObject()
            .put("enabled", true)
            .put("volume", 100)
            .put("notifications", true)
            .put("trayIcon", false)
            .put("quiet", JSONObject().put("enabled", false))
            .put("rules", rules)
    }

    companion object {
        const val RULE_ARRIVAL = "phone-arrival"
        const val RULE_WEIGHED = "phone-weighed"
        const val RULE_OFFLINE = "phone-offline"
    }
}

/** An alert as the phone keeps it, for the list on the home screen. */
data class Received(
    val at: Long,
    val pc: String,
    val ruleId: String,
    val title: String,
    val message: String,
    /** The camera picture fetched when it came, a file in the app's storage. */
    val picture: String? = null,
) {
    val loud get() = ruleId == AlertChoices.RULE_ARRIVAL

    fun toJson(): JSONObject = JSONObject().put("at", at).put("pc", pc).put("ruleId", ruleId)
        .put("title", title).put("message", message).put("picture", picture ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject) = Received(
            at = o.optLong("at"),
            pc = o.optString("pc"),
            ruleId = o.optString("ruleId"),
            title = o.optString("title"),
            message = o.optString("message"),
            picture = if (o.isNull("picture")) null else o.optString("picture"),
        )
    }
}

/** "36,420 lb" */
fun formatWeight(weight: Double, unit: String): String =
    "%,d %s".format(Math.round(weight), if (unit == "kg") "kg" else "lb")
