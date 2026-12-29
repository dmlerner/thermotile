package com.thermotile

import com.wearcommon.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class PendingTest {
    @Test fun emptyUntilATap() {
        assertTrue(Pending().isEmpty)
        assertFalse(Pending(mode = Mode.COOL).isEmpty)
        assertNull(Send.sendingLine(Pending()))
    }

    @Test fun sendingLineNamesEachTap() {
        assertEquals("Sending Cool…", Send.sendingLine(Pending(mode = Mode.COOL)))
        assertEquals("Sending 71°, Heater off…", Send.sendingLine(Pending(target = 71, heater = false)))
    }

    @Test fun minusKeepsANewerTapOfTheSameKind() {
        val now = Pending(target = 72, mode = Mode.COOL, tappedAt = 5)
        // 71 went out, but + was tapped again meanwhile: 72 still has to go. Cool went out.
        assertEquals(Pending(target = 72, tappedAt = 5), now.minus(Pending(target = 71, mode = Mode.COOL)))
        assertEquals(Pending(), now.minus(Pending(target = 72, mode = Mode.COOL)))
    }

    @Test fun retriesNetworkAndServerErrorsForTwoMinutes() {
        assertTrue(Send.shouldRetry(SocketTimeoutException(), 0))
        assertTrue(Send.shouldRetry(HaHttpException(502, "bad gateway"), 60_000))
        assertFalse(Send.shouldRetry(IOException("down"), Send.GIVE_UP_MS))
    }

    @Test fun neverRetriesClientErrors() {
        assertFalse(Send.shouldRetry(HaHttpException(401, "token"), 0))
        assertFalse(Send.shouldRetry(HaHttpException(400, "bad"), 0))
    }

    @Test fun notSentSaysWhatAndWhy() {
        assertEquals("Cool not sent: Can't reach HA", Send.notSentLine(Pending(mode = Mode.COOL), Send.reason(IOException())))
        assertEquals("71° not sent: HA token rejected", Send.notSentLine(Pending(target = 71), Send.reason(HaHttpException(401, ""))))
    }
}
