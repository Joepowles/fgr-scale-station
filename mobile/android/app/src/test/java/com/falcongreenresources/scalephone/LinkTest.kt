package com.falcongreenresources.scalephone

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ModelTest {
    @Test
    fun theQrCodeOfThePhonesTabIsRead() {
        // As phones.rs pair_url writes it.
        val link = PairLink.parse("falconscale://pair?pc=Sam%27s%20PC&hosts=192.168.1.20,10.0.0.5&port=47952&code=004213")!!
        assertEquals("Sam's PC", link.pc)
        assertEquals(listOf("192.168.1.20", "10.0.0.5"), link.hosts)
        assertEquals(47952, link.port)
        assertEquals("004213", link.code)
        assertNull(PairLink.parse("https://example.com/pair?code=004213"))
        assertNull(PairLink.parse("falconscale://pair?code=12"))
    }

    @Test
    fun theRulesAreTheAlertsTabsShape() {
        val rules = AlertChoices(arrivalWeight = 2500, weighed = true).toPcRules()
        assertEquals(true, rules.getBoolean("enabled"))
        val arrival = rules.getJSONArray("rules").getJSONObject(0)
        assertEquals("weightAbove", arrival.getString("kind"))
        assertEquals(2500, arrival.getInt("threshold"))
        assertEquals(true, arrival.getBoolean("enabled"))
        assertEquals(true, rules.getJSONArray("rules").getJSONObject(1).getBoolean("enabled"))
        assertEquals(false, rules.getJSONArray("rules").getJSONObject(2).getBoolean("enabled"))
    }

    @Test
    fun weightsReadAsTheyDoOnThePc() {
        assertEquals("36,420 lb", formatWeight(36419.6, "lb"))
        assertEquals("980 kg", formatWeight(980.0, "kg"))
    }

    @Test
    fun theLiveCameraIsCutIntoPictures() {
        val a = byteArrayOf(-1, -40, 1, 2, 3, -1, -39)
        val b = byteArrayOf(-1, -40, 9, -1, -39)
        fun part(p: ByteArray) = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${p.size}\r\n\r\n".toByteArray() + p + "\r\n".toByteArray()
        val reader = MjpegReader(ByteArrayInputStream(part(a) + part(b)))
        assertTrue(reader.next()!!.contentEquals(a))
        assertTrue(reader.next()!!.contentEquals(b))
        assertNull(reader.next())
    }
}

/** A PC speaking phones.rs's protocol, one connection at a time. */
private class FakePc {
    val server = ServerSocket(0)
    val port get() = server.localPort
    val heard = LinkedBlockingQueue<JSONObject>()
    @Volatile var socket: Socket? = null

    fun accept() = Thread {
        val s = server.accept()
        socket = s
        s.getInputStream().bufferedReader().lineSequence().forEach { heard.put(JSONObject(it)) }
    }.apply { isDaemon = true; start() }

    fun say(message: String) {
        val out = socket!!.getOutputStream()
        out.write((message + "\n").toByteArray())
        out.flush()
    }

    fun next(type: String): JSONObject {
        while (true) {
            val m = heard.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no $type came")
            if (m.getString("type") == type) return m
        }
    }
}

private class FakeHost(val pc: Pc) : LinkHost {
    override fun pcs() = listOf(pc)
    var choicesNow = AlertChoices()
    override fun choices() = choicesNow
    override val version = MutableStateFlow(0)
    override val visible = MutableStateFlow(true)
    override var lastPc = ""
    override fun connect(host: String, port: Int) = Socket().apply { connect(InetSocketAddress(host, port), 2000) }
    val states = LinkedBlockingQueue<LinkState>()
    override fun state(state: LinkState) { states.put(state) }
    var pictures: Int? = null
    override fun welcomed(pc: Pc, name: String, hosts: List<String>, host: String, pictures: Int?) { this.pictures = pictures }
    val statuses = LinkedBlockingQueue<String>()
    override fun status(status: JSONObject?) { statuses.put(status?.toString() ?: "null") }
    val alerts = LinkedBlockingQueue<JSONObject>()
    override fun alert(pc: Pc, pcName: String, alert: JSONObject, at: Long) { alerts.put(alert) }
    val updates = LinkedBlockingQueue<Pair<Long, String>>()
    override fun update(pc: Pc, alertAt: Long, message: String) { updates.put(alertAt to message) }
    val refusals = CompletableDeferred<String>()
    override fun refused(pc: Pc, message: String) { refusals.complete(message) }
}

class LinkTest {
    private fun connected(states: LinkedBlockingQueue<LinkState>): LinkState.Connected {
        while (true) {
            val s = states.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("never connected")
            if (s is LinkState.Connected) return s
        }
    }

    @Test
    fun saysHelloWithItsRulesGetsAlertsOnceAndAcksThem() = runBlocking {
        val pc = FakePc()
        pc.accept()
        val host = FakeHost(Pc("phone-1", "OFFICE-1", listOf("127.0.0.1"), pc.port, "secret"))
        val job = launch(Dispatchers.IO) { Link(host).run() }
        withContext(Dispatchers.IO) {
            val hello = pc.next("hello")
            assertEquals("secret", hello.getString("token"))
            assertEquals("weightAbove", hello.getJSONObject("alerts").getJSONArray("rules").getJSONObject(0).getString("kind"))
            assertEquals(true, pc.next("statuses").getBoolean("on"))

            pc.say("""{"type":"welcome","pc":"OFFICE-1","version":"0.2.17","protocol":1,"hosts":["127.0.0.1"],"pictures":47953,"status":{"weight":0}}""")
            assertEquals("OFFICE-1", connected(host.states).pc)
            assertEquals(47953, host.pictures)
            assertEquals("OFFICE-1", host.lastPc)

            val alert = """{"type":"alert","id":7,"at":1700000000000,"alert":{"ruleId":"phone-arrival","name":"Truck on the scale","message":"36,420 lb on the scale"}}"""
            pc.say(alert)
            assertEquals(7, pc.next("ack").getInt("id"))
            assertEquals("36,420 lb on the scale", host.alerts.poll(5, TimeUnit.SECONDS)!!.getString("message"))
            // Sent again (the ack was lost on the way): acked again, not given twice.
            pc.say(alert)
            assertEquals(7, pc.next("ack").getInt("id"))
            assertNull(host.alerts.poll(300, TimeUnit.MILLISECONDS))

            // The truck settles: the alert gets its weight, once, acked by the update's own id.
            val update = """{"type":"update","id":8,"at":1700000030000,"alert":7,"alertAt":1700000000000,"message":"72,340 lb weighed"}"""
            pc.say(update)
            assertEquals(8, pc.next("ack").getInt("id"))
            assertEquals(1700000000000L to "72,340 lb weighed", host.updates.poll(5, TimeUnit.SECONDS))
            pc.say(update)
            assertEquals(8, pc.next("ack").getInt("id"))
            assertNull(host.updates.poll(300, TimeUnit.MILLISECONDS))

            // Off screen: the PC is told to stop sending the weight.
            host.visible.value = false
            assertEquals(false, pc.next("statuses").getBoolean("on"))
            // A rule changed on the phone goes to the PC.
            host.choicesNow = AlertChoices(arrivalWeight = 5000)
            host.version.value += 1
            assertEquals(5000, pc.next("alerts").getJSONObject("alerts").getJSONArray("rules").getJSONObject(0).getInt("threshold"))
        }
        job.cancel()
    }

    @Test
    fun aPcThatForgotThePhoneIsReported() = runBlocking {
        val pc = FakePc()
        pc.accept()
        val host = FakeHost(Pc("phone-1", "OFFICE-1", listOf("127.0.0.1"), pc.port, "old"))
        val job = launch(Dispatchers.IO) { Link(host).run() }
        withContext(Dispatchers.IO) {
            pc.next("hello")
            pc.say("""{"type":"error","message":"This phone is not paired with this PC, or was removed. Pair it again."}""")
            pc.socket!!.close()
        }
        assertTrue(withTimeout(5000) { host.refusals.await() }.contains("not paired"))
        job.cancel()
    }

    @Test
    fun noPcAnsweringIsUnreachable() = runBlocking {
        val closed = ServerSocket(0).let { val p = it.localPort; it.close(); p }
        val host = FakeHost(Pc("phone-1", "OFFICE-1", listOf("127.0.0.1"), closed, "t"))
        val job = launch(Dispatchers.IO) { Link(host).run() }
        val state = withContext(Dispatchers.IO) {
            var s: LinkState?
            do { s = host.states.poll(5, TimeUnit.SECONDS) } while (s != null && s !is LinkState.Unreachable)
            s
        }
        assertEquals(LinkState.Unreachable(listOf("OFFICE-1")), state)
        job.cancel()
    }
}

class PairingTest {
    @Test
    fun pairsAndKeepsTheTokenAndTheAddresses() = runBlocking {
        val pc = FakePc()
        pc.accept()
        val paired = launch(Dispatchers.IO) {
            val m = pc.next("pair")
            assertEquals("004213", m.getString("code"))
            assertEquals("android", m.getString("platform"))
            pc.say("""{"type":"paired","phone":"p1","token":"tok"}""")
            pc.say("""{"type":"welcome","pc":"OFFICE-1","hosts":["10.0.0.5","127.0.0.1"],"pictures":47953,"status":null}""")
        }
        val result = pairWith(PairLink("", listOf("127.0.0.1"), pc.port, "004213"), "Pixel") { h, p -> Socket(h, p) }
        paired.join()
        assertEquals(Pc("p1", "OFFICE-1", listOf("127.0.0.1", "10.0.0.5"), pc.port, "tok"), result)
    }

    @Test
    fun aWrongCodeSaysWhy() = runBlocking {
        val pc = FakePc()
        pc.accept()
        launch(Dispatchers.IO) {
            pc.next("pair")
            pc.say("""{"type":"error","message":"That code is wrong or has expired."}""")
        }
        val error = runCatching { pairWith(PairLink("", listOf("127.0.0.1"), pc.port, "111111"), "Pixel") { h, p -> Socket(h, p) } }.exceptionOrNull()
        assertEquals("That code is wrong or has expired.", error?.message)
    }
}
