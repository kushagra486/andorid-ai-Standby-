package com.nova.voice

import com.nova.home.PiDeckLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MicStreamTest {
    @Test fun backoffDoublesUpToThirtySeconds() {
        assertEquals(1000L, MicStream.backoffMs(0))
        assertEquals(1000L, MicStream.backoffMs(1))
        assertEquals(2000L, MicStream.backoffMs(2))
        assertEquals(16000L, MicStream.backoffMs(5))
        assertEquals(30000L, MicStream.backoffMs(6))
        assertEquals(30000L, MicStream.backoffMs(50))
    }

    @Test fun peakFindsTheLoudestSample() {
        assertEquals(0, MicStream.peak(ShortArray(1280)))
        val f = ShortArray(1280) { if (it == 640) Short.MIN_VALUE else 100 }
        assertEquals(32767, MicStream.peak(f))
    }

    @Test fun streamsOnlyWhenOnLinkedAndAllowed() {
        assertTrue(MicStream.wanted(enabled = true, configured = true, micAllowed = true))
        assertFalse(MicStream.wanted(enabled = false, configured = true, micAllowed = true))
        assertFalse(MicStream.wanted(enabled = true, configured = false, micAllowed = true))
        assertFalse(MicStream.wanted(enabled = true, configured = true, micAllowed = false))
    }

    @Test fun eachNameWakesOneAssistant() {
        assertEquals(com.nova.ai.Callee.NOVA, WakeWord.wakeTarget("{\"text\":\"hey nova\"}", false, 2))
        assertEquals(com.nova.ai.Callee.JARVIS, WakeWord.wakeTarget("{\"text\":\"hey jarvis\"}", false, 2))
        assertEquals(null, WakeWord.wakeTarget("{\"text\":\"hey friday\"}", false, 3))   // the Pi's name
        assertFalse(WakeWord.GRAMMAR.contains("friday"))
    }

    @Test fun micEndpointSitsBesideThePushAddress() {
        assertEquals("http://192.168.1.40:8766/phone/mic", PiDeckLink.endpoint("http://192.168.1.40:8766/phone/push", "/phone/mic"))
    }
}
