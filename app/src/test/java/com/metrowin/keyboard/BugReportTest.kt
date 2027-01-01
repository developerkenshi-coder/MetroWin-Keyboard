package com.metrowin.keyboard

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The bug ticket: where it goes, what it says, what is attached. */
@RunWith(RobolectricTestRunner::class)
class BugReportTest {
    private val app = ApplicationProvider.getApplicationContext<KeyboardApp>()

    @Test fun theMailIsReadyToSend() {
        val log = Uri.parse("content://x/log.txt")
        val mail = BugReport.mail(app, "  The keys stop  ", log)
        assertArrayEquals(arrayOf("developerkenshi@gmail.com"), mail.getStringArrayExtra(Intent.EXTRA_EMAIL))
        assertEquals("TICKET BUG REPORT METROWIN KEYBOARD", mail.getStringExtra(Intent.EXTRA_SUBJECT))
        val body = mail.getStringExtra(Intent.EXTRA_TEXT)!!
        assertTrue(body, body.startsWith("The keys stop\n\n---\nMetroWin Keyboard "))
        assertTrue(body, body.contains("Keyboard enabled: no") && body.contains("Languages: "))
        @Suppress("DEPRECATION") assertEquals(log, mail.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertTrue(mail.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test fun withoutALogTheMailHasNoAttachment() = assertFalse(BugReport.mail(app, "x", null).hasExtra(Intent.EXTRA_STREAM))

    @Test fun aFreezeShowsTheMainThreadAndTheOneItWaitsFor() {
        val main = "\"main\" prio=5 tid=1 Blocked\n  - waiting to lock <0x1> held by thread 12"
        val holder = "\"worker\" prio=5 tid=12 Runnable\n  at a.b.C"
        assertEquals("$main\n\n$holder", BugReport.stuckStacks("header\n\n$main\n\n\"other\" tid=2 Waiting\n  at x\n\n$holder\n"))
        assertEquals("", BugReport.stuckStacks("nothing"))
    }
}
