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
}
