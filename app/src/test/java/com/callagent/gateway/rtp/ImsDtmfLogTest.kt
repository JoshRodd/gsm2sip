package com.callagent.gateway.rtp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class ImsDtmfLogTest {
    @Test fun `reads the digit from the raw message`() {
        assertEquals('5', ImsDtmfLog.digit("[1] onCallSessionDtmfReceived digit=5"))
        assertEquals('*', ImsDtmfLog.digit("[1] onCallSessionDtmfReceived digit=*"))
        assertEquals('#', ImsDtmfLog.digit("[0] onCallSessionDtmfReceived digit=#"))
        assertEquals('0', ImsDtmfLog.digit("[1] onCallSessionDtmfReceived digit=0"))
    }

    @Test fun `reads the digit from a full logcat line`() {
        val line = "12-12 14:50:37.977  2593  2593 D ImsPhoneCallTracker: [1] onCallSessionDtmfReceived digit=7"
        assertEquals('7', ImsDtmfLog.digit(line))
    }

    @Test fun `letters are upper-cased and only DTMF keys count`() {
        assertEquals('A', ImsDtmfLog.digit("[1] onCallSessionDtmfReceived digit=a"))
        assertNull(ImsDtmfLog.digit("[1] onCallSessionDtmfReceived digit=x"))
        assertNull(ImsDtmfLog.digit("[1] onCallSessionDtmfReceived digit="))
    }

    @Test fun `other telephony lines report nothing`() {
        assertNull(ImsDtmfLog.digit("[1] startDtmf"))
        assertNull(ImsDtmfLog.digit("[1] onCallSessionDtmfReceived"))
        assertNull(ImsDtmfLog.digit("gsm2sip-pid:1234"))
        assertNull(ImsDtmfLog.digit(""))
    }

    @Test fun `the command follows only that tag from the given moment`() {
        val cmd = ImsDtmfLog.command("12-12 14:50:00.000")
        assertTrue(cmd.contains("-b radio"))
        assertTrue(cmd.contains("-T '12-12 14:50:00.000'"))
        assertTrue(cmd.contains("ImsPhoneCallTracker:D '*:S'"))
        assertTrue(cmd.startsWith("echo gsm2sip-pid:\$\$; exec logcat"))
    }

    @Test fun `the timestamp is in logcat's format`() {
        assertTrue(Regex("""\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}""").matches(ImsDtmfLog.timestamp(Date(0))))
    }
}
