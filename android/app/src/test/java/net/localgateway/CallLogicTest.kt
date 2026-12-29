package net.localgateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for call safety rules, call-state tracking and correlation. */
class CallLogicTest {

    @Test
    fun apiDestinationValidationMatchesRustRules() {
        assertTrue(CallSafety.isValidApiDestination("+15551234567"))
        assertTrue(CallSafety.isValidApiDestination("5551234"))
        assertTrue(CallSafety.isValidApiDestination("+1 (555) 123-4567"))
        assertTrue(CallSafety.isValidApiDestination("12 34 56"))
        assertFalse(CallSafety.isValidApiDestination(""))
        assertFalse(CallSafety.isValidApiDestination("12"))
        assertFalse(CallSafety.isValidApiDestination("*#06#"))
        assertFalse(CallSafety.isValidApiDestination("*100#"))
        assertFalse(CallSafety.isValidApiDestination("12+3456"))
        assertFalse(CallSafety.isValidApiDestination("abc12345"))
        assertFalse(CallSafety.isValidApiDestination("+12345678901234567890123456789012345"))
    }

    @Test
    fun callStateTrackerIncomingAnsweredAndEnded() {
        var now = 1_000L
        val t = CallStateTracker { now }

        val ring = t.onState(CallStateTracker.STATE_RINGING, "+15551230000")
        assertNotNull(ring)
        assertEquals(CallStateTracker.Kind.RINGING, ring!!.kind)
        assertEquals("in", ring.direction)
        assertEquals("+15551230000", ring.peer)
        assertEquals(1_000L, ring.timestampMs)

        // Duplicate ringing callback with the same number is ignored.
        assertNull(t.onState(CallStateTracker.STATE_RINGING, "+15551230000"))

        // Ringing callback later carries the caller number.
        val withPeer = t.onState(CallStateTracker.STATE_RINGING, "+15559876543")
        assertNotNull(withPeer)
        assertEquals(CallStateTracker.Kind.RINGING_PEER, withPeer!!.kind)
        assertEquals("+15559876543", withPeer.peer)

        now = 3_000L
        val answer = t.onState(CallStateTracker.STATE_OFFHOOK, null)
        assertNotNull(answer)
        assertEquals(CallStateTracker.Kind.ANSWERED, answer!!.kind)
        assertEquals("in", answer.direction)
        assertEquals("+15559876543", answer.peer)

        now = 13_000L
        val end = t.onState(CallStateTracker.STATE_IDLE, null)
        assertNotNull(end)
        assertEquals(CallStateTracker.Kind.ENDED, end!!.kind)
        assertEquals("in", end.direction)
        assertEquals("+15559876543", end.peer)
        assertEquals(10L, end.durationSec)

        // Idle -> idle produces nothing.
        assertNull(t.onState(CallStateTracker.STATE_IDLE, null))
    }

    @Test
    fun callStateTrackerMissedAndRejectedWhileRinging() {
        var now = 5_000L
        val t = CallStateTracker { now }
        val ring = t.onState(CallStateTracker.STATE_RINGING, "+15550001111")
        assertEquals("+15550001111", ring!!.peer)
        now = 9_000L
        val missed = t.onState(CallStateTracker.STATE_IDLE, null)
        assertNotNull(missed)
        assertEquals(CallStateTracker.Kind.ENDED, missed!!.kind)
        assertEquals(0L, missed.durationSec)
        assertEquals("+15550001111", missed.peer)
        assertEquals(5_000L, missed.timestampMs)
    }

    @Test
    fun callStateTrackerOutgoingCall() {
        var now = 20_000L
        val t = CallStateTracker { now }
        val offhook = t.onState(CallStateTracker.STATE_OFFHOOK, null)
        assertNotNull(offhook)
        assertEquals(CallStateTracker.Kind.ANSWERED, offhook!!.kind)
        assertEquals("out", offhook.direction)
        assertNull(offhook.peer)
        assertEquals(20_000L, offhook.timestampMs)

        now = 29_000L
        val ended = t.onState(CallStateTracker.STATE_IDLE, null)
        assertNotNull(ended)
        assertEquals(CallStateTracker.Kind.ENDED, ended!!.kind)
        assertEquals("out", ended.direction)
        assertNull(ended.peer)
        assertEquals(9L, ended.durationSec)
        assertEquals(20_000L, ended.timestampMs)
    }

    @Test
    fun callCorrelationMatchesByNumberAndExpires() {
        CallCorrelation.clear()
        assertNull(CallCorrelation.takeForOutgoing("+15550001111", 1, now = 100_000L))

        CallCorrelation.add(CallCorrelation.PendingPlacement("rust-1", "+15550001111", 1, 0, 100_000L, "api"))
        CallCorrelation.add(CallCorrelation.PendingPlacement("rust-2", "+15550002222", 2, 1, 101_000L, "api"))
        assertEquals(2, CallCorrelation.size())

        // Last-9-digits match with a different country-code formatting.
        val p = CallCorrelation.takeForOutgoing("5550001111", 1, now = 102_000L)
        assertNotNull(p)
        assertEquals("rust-1", p!!.rustCallId)
        assertEquals(1, CallCorrelation.size())

        // Unknown number falls back to the newest pending placement (within window).
        val fallback = CallCorrelation.takeForOutgoing("+19998887777", 2, now = 103_000L)
        assertNotNull(fallback)
        assertEquals("rust-2", fallback!!.rustCallId)

        // Expired entries are dropped.
        CallCorrelation.add(CallCorrelation.PendingPlacement("rust-3", "+15550003333", 1, 0, 200_000L, "api"))
        assertNull(CallCorrelation.takeForOutgoing(null, null, now = 330_000L))
        assertEquals(0, CallCorrelation.size())

        // Peer matching helper.
        assertTrue(CallCorrelation.peerMatches("+1 555 000 3333", "5550003333"))
        assertTrue(CallCorrelation.peerMatches("+15550003333", "+15550003333"))
        assertFalse(CallCorrelation.peerMatches("+15550003333", "5550004444"))
        assertFalse(CallCorrelation.peerMatches("", "+15550003333"))
        // Exact short codes match, different short codes do not.
        assertTrue(CallCorrelation.peerMatches("123", "123"))
        assertFalse(CallCorrelation.peerMatches("123", "456"))
        CallCorrelation.clear()
    }
}
