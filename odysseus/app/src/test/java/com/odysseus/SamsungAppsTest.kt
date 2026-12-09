package com.odysseus

import com.odysseus.policy.SamsungApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SamsungAppsTest {
    private val dialer = "com.samsung.android.dialer"
    private val messages = "com.samsung.android.messaging"
    private val contacts = "com.samsung.android.app.contacts"
    private val clock = "com.sec.android.app.clockpackage"
    private val camera = "com.sec.android.app.camera"
    private val gallery = "com.sec.android.gallery3d"
    private val keyboard = "com.samsung.android.honeyboard"

    /** The same rules as policy.json. */
    private val samsung = SamsungApps(
        families = listOf("com.samsung.*", "com.sec.*"),
        keep = setOf(camera),
        untilReplaced = mapOf(
            dialer to listOf("default:dialer"),
            messages to listOf("default:sms"),
            contacts to listOf("com.google.android.contacts"),
            clock to listOf("com.google.android.deskclock"),
        ),
        needs = mapOf(
            camera to listOf(gallery),
            dialer to listOf(contacts),
        ),
        alsoHide = emptySet(),
    )

    @Test
    fun familiesCoverSamsungAndNothingElse() {
        assertTrue(samsung.isSamsung("com.samsung.android.app.notes"))
        assertTrue(samsung.isSamsung("com.sec.android.app.sbrowser"))
        assertFalse(samsung.isSamsung("com.google.android.gm"))
        assertFalse(samsung.isSamsung("com.samsungfans.app"))
        assertFalse(samsung.isSamsung("com.android.settings"))
    }

    @Test
    fun freshPhoneKeepsWhatItNeedsAndNothingMore() {
        // Samsung's Phone, Messages and keyboard are the defaults; no Google replacement installed yet.
        val kept = samsung.kept(setOf(dialer, messages, keyboard)) { false }
        assertEquals(setOf(camera, gallery, dialer, messages, contacts, clock, keyboard), kept)
        assertFalse("Samsung Notes is not kept", "com.samsung.android.app.notes" in kept)
    }

    @Test
    fun googleReplacementsHideSamsungApps() {
        // Google's Phone and Messages are the defaults, and Google's Contacts and Clock are installed.
        val installed = setOf("default:dialer", "default:sms", "com.google.android.contacts", "com.google.android.deskclock")
        val kept = samsung.kept(setOf("com.google.android.dialer", "com.google.android.apps.messaging", keyboard)) { it in installed }
        assertEquals(setOf(camera, gallery, keyboard), kept)
    }

    @Test
    fun samsungDialerKeepsItsContactsEvenWithGoogleContacts() {
        val kept = samsung.kept(setOf(dialer)) { it == "com.google.android.contacts" }
        assertTrue(dialer in kept)
        assertTrue("the dialer needs Samsung's Contacts", contacts in kept)
    }

    @Test
    fun aDefaultAppStaysEvenWithoutARule() {
        val kept = samsung.kept(setOf("com.samsung.android.app.galaxyfinder", "com.google.android.dialer")) { true }
        assertTrue("com.samsung.android.app.galaxyfinder" in kept)
        assertFalse("only Samsung defaults are listed", "com.google.android.dialer" in kept)
    }
}
