package com.nova.voice

import com.nova.ai.Callee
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
class CallTest {
    @Test fun `wake word tells NOVA and JARVIS apart`() {
        assertEquals(Callee.NOVA, WakeWord.wakeTarget("""{"text":"hey nova"}""", false, 2))
        assertEquals(Callee.JARVIS, WakeWord.wakeTarget("""{"text":"hey jarvis"}""", false, 2))
        assertEquals(Callee.JARVIS, WakeWord.wakeTarget("""{"text":"hey jar vis"}""", false, 1))
        assertEquals(Callee.JARVIS, WakeWord.wakeTarget("""{"partial":"hey travis"}""", true, 2))
        assertNull(WakeWord.wakeTarget("""{"partial":"jarvis"}""", true, 2))
        assertEquals(Callee.JARVIS, WakeWord.wakeTarget("""{"text":"jarvis"}""", false, 2))
        assertNull(WakeWord.wakeTarget("""{"partial":"hey jarvis"}""", true, 1))
        assertNull(WakeWord.wakeTarget("""{"text":"[unk]"}""", false, 3))
        assertTrue(WakeWord.isWake("""{"text":"hey nova"}""", false, 1))
    }

    @Test fun `hang-up phrases end a call and nothing else does`() {
        for (s in listOf("bye", "Bye!", "goodbye", "hang up", "end call", "end the call", "okay bye", "that's all")) assertTrue(s, Assistant.isHangUp(s))
        for (s in listOf("say bye to mum", "what's the weather", "byebye world", "")) assertFalse(s, Assistant.isHangUp(s))
    }

    @Test fun `switching assistants by voice`() {
        assertEquals(Callee.JARVIS, Assistant.switchTo("Switch to JARVIS"))
        assertEquals(Callee.NOVA, Assistant.switchTo("talk to NØVA"))
        assertNull(Assistant.switchTo("switch to the lights"))
    }
}
