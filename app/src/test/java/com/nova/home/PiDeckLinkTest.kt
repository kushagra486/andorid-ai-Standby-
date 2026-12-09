package com.nova.home

import com.nova.core.BatteryInfo
import com.nova.core.DataHub
import com.nova.core.MediaInfo
import com.nova.core.NotificationItem
import com.nova.core.WifiInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PiDeckLinkTest {

    @After fun reset() {
        DataHub.battery = BatteryInfo(); DataHub.wifi = WifiInfo(); DataHub.media = null; DataHub.notifications = emptyList()
    }

    private fun setUp() {
        DataHub.battery = BatteryInfo(percent = 64, charging = true)
        DataHub.wifi = WifiInfo(enabled = true, connected = true, name = "Home", online = true)
        DataHub.media = MediaInfo("Spotify", "com.spotify.music", "Song", "Artist", "", true, 0, 0, 0, null)
        DataHub.notifications = listOf(
            NotificationItem("WhatsApp", "Mum", "Dinner?", 2, "a"),
            NotificationItem("WhatsApp", "Dad", "Call me", 1, "b"),
            NotificationItem("Gmail", "Bill", "Due", 3, "c"),
        )
    }

    @Test fun `payload carries status and app counts but no notification text by default`() {
        setUp()
        val o = PiDeckLink.payload("ZenFone", shareNotifications = false, now = 10)
        assertEquals("ZenFone", o.getString("device"))
        assertEquals(64, o.getInt("battery"))
        assertTrue(o.getBoolean("charging"))
        val status = o.getJSONObject("status")
        assertEquals("Home", status.getString("Wi-Fi"))
        assertEquals("Playing: Song – Artist (Spotify)", status.getString("Music"))
        val apps = o.getJSONArray("apps")
        val whatsapp = (0 until apps.length()).map { apps.getJSONObject(it) }.first { it.getString("name") == "WhatsApp" }
        assertEquals("2 notifications", whatsapp.getString("detail"))
        assertFalse(o.has("notifications"))
        assertFalse(o.toString().contains("Dinner"))
    }

    @Test fun `notification text only when shared, newest first`() {
        setUp()
        val notes = PiDeckLink.payload("P", shareNotifications = true).getJSONArray("notifications")
        assertEquals(3, notes.length())
        assertEquals("Bill", notes.getJSONObject(0).getString("title"))
    }

    @Test fun `reply parsing`() {
        val s = PiDeckLink.parseReply("""{"ok":true,"pi":{"name":"raspberrypi","temp_c":51.5,"cpu":12,"memory":40.2,"disk":63,"uptime_s":3600}}""", now = 5)!!
        assertEquals("raspberrypi", s.name); assertEquals(51.5, s.tempC!!, 0.01); assertEquals(3600L, s.uptimeS)
        val partial = PiDeckLink.parseReply("""{"ok":true,"pi":{"temp_c":null,"cpu":5}}""")!!
        assertNull(partial.tempC); assertEquals(5.0, partial.cpu!!, 0.01)
        assertNull(PiDeckLink.parseReply("""{"ok":true}"""))
        assertNull(PiDeckLink.parseReply("""{"ok":true,"pi":{}}"""))
        assertNull(PiDeckLink.parseReply("not json"))
    }

    @Test fun `bridge endpoints sit next to the push address`() {
        assertEquals("http://192.168.1.40:8766/phone/status", PiDeckLink.endpoint("http://192.168.1.40:8766/phone/push", "/phone/status"))
        assertEquals("http://pi.local:8766/phone/control", PiDeckLink.endpoint(" http://pi.local:8766/phone/push/ ", "/phone/control"))
        assertEquals("https://pi.example/phone/status", PiDeckLink.endpoint("https://pi.example/other/path", "/phone/status"))
        assertEquals("", PiDeckLink.endpoint("", "/phone/status"))
    }

    @Test fun `dashboard parses live numbers, crashes and AI mode`() {
        val d = PiDeckLink.parseDashboard(org.json.JSONObject("""{"cpu":12.5,"load":[0.4,0.3,0.2],
            "memory":{"percent":61,"available_mb":1480,"total_mb":3796,"swap_percent":9},"disk":{"percent":40,"free_gb":33.1},
            "temp_c":51.2,"throttled_now":false,"alerts":[{"text":"Disk getting full","level":"warn","at":1}],"control":true,
            "housekeeping":{"lines":["All tidy"],"cleanable":"1.2 GB","at":3},
            "crashes":{"failed_services":["foo.service"],"unhealthy_containers":[],"log_errors":4},
            "ai":{"mode":"auto","routing":"task","current":null,"routes":[]}}"""), now = 9)
        assertEquals(12.5, d.cpu!!, 0.01); assertEquals(1480, d.availableMb); assertEquals(33.1, d.freeGb!!, 0.01)
        assertTrue(d.control); assertEquals(listOf("Disk getting full"), d.alerts); assertEquals("1.2 GB", d.cleanable)
        assertEquals(1, d.crashCount); assertEquals(4, d.logErrors); assertEquals("auto", d.aiMode); assertEquals("task", d.routing)
        val empty = PiDeckLink.parseDashboard(org.json.JSONObject("{}"))
        assertNull(empty.cpu); assertFalse(empty.control); assertEquals(0, empty.crashCount); assertEquals("", empty.cleanable)
    }

    @Test fun `jarvis replies give the answer, the model and pending approvals`() {
        val j = PiDeckLink.parseJarvis(org.json.JSONObject("""{"session":"s","backend":"groq","model":"llama","task":"system",
            "events":[{"type":"tool","name":"x","text":"y"},{"type":"assistant","text":"Disk is 40% full."}],
            "pending":[{"id":"t1","name":"shell","summary":"Run df -h","reason":"r"}]}"""))
        assertEquals("Disk is 40% full.", j.text); assertEquals("groq", j.backend); assertEquals("llama", j.model)
        assertEquals(listOf("t1" to "Run df -h"), j.pending)
        val n = PiDeckLink.parseJarvis(org.json.JSONObject("""{"backend":null,"model":null,"events":[{"type":"notice","text":"No AI reachable"}]}"""))
        assertEquals("", n.text); assertEquals("", n.backend); assertEquals(listOf("No AI reachable"), n.notices)
    }

    @Test fun `bridge errors read as sentences`() {
        assertEquals("Phone control is off. Turn it on in PiDeck → Phone.",
            PiDeckLink.explain(com.nova.integrations.HttpException(403, """{"ok":false,"error":"Phone control is off. Turn it on in PiDeck → Phone."}""")))
        assertTrue(PiDeckLink.explain(com.nova.integrations.HttpException(401, "")).contains("key"))
        assertTrue(PiDeckLink.explain(java.net.ConnectException("refused")).startsWith("Couldn't reach PiDeck"))
    }
}
