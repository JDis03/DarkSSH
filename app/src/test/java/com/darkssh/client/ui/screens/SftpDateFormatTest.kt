package com.darkssh.client.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

/** SftpEntry.modifiedTime is milliseconds; it used to be multiplied by 1000 again (year 58923). */
class SftpDateFormatTest {
    private val utc = TimeZone.getTimeZone("UTC")

    @Test
    fun `formats a millisecond timestamp with its real year`() {
        // 1_781_000_000 s = 2026-06-09T10:13:20Z
        assertEquals("Jun 09, 2026", formatDate(1_781_000_000_000L, Locale.US, utc))
    }

    @Test
    fun `epoch zero is 1970, not a far future year`() {
        assertEquals("Jan 01, 1970", formatDate(0L, Locale.US, utc))
    }
}
