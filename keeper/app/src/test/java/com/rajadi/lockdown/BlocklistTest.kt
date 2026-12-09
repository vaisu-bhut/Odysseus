package com.rajadi.lockdown

import com.rajadi.lockdown.policy.Blocklist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BlocklistTest {
    private val list = Blocklist(
        packages = listOf("com.instagram.*", "com.zhiliaoapp.musically", "org.mozilla.*"),
        games = true,
        onlyBrowser = "com.brave.browser",
        sites = emptyList(),
    )

    @Test
    fun familiesMatchEveryAppUnderThemButNotLookalikes() {
        assertTrue(Blocklist.matches("com.instagram.*", "com.instagram.android"))
        assertTrue(Blocklist.matches("com.instagram.*", "com.instagram.lite"))
        assertTrue(Blocklist.matches("com.instagram.*", "com.instagram.barcelona")) // Threads
        assertTrue(Blocklist.matches("com.instagram.*", "com.instagram"))
        assertFalse(Blocklist.matches("com.instagram.*", "com.instagramfans.app"))
        assertFalse(Blocklist.matches("com.facebook.*", "com.whatsapp"))
    }

    @Test
    fun exactNamesMatchOnlyThemselves() {
        assertTrue(Blocklist.matches("com.zhiliaoapp.musically", "com.zhiliaoapp.musically"))
        assertFalse(Blocklist.matches("com.zhiliaoapp.musically", "com.zhiliaoapp.musically.go"))
    }

    @Test
    fun reasons() {
        assertEquals("on the blocklist", list.reason("com.instagram.android", isGame = false, opensAnyWebLink = false))
        assertEquals("a game", list.reason("com.king.candycrushsaga", isGame = true, opensAnyWebLink = false))
        assertEquals("a browser", list.reason("com.some.browser", isGame = false, opensAnyWebLink = true))
        assertNull(list.reason("com.brave.browser", isGame = false, opensAnyWebLink = true))
        assertNull(list.reason("com.Slack", isGame = false, opensAnyWebLink = false))
        assertNull(list.reason("com.linkedin.android", isGame = false, opensAnyWebLink = false))
    }

    /** The real policy: the apps the user asked for stay, the ones they ruled out are caught. */
    @Test
    fun policyFileKeepsWorkAppsAndBlocksFeeds() {
        val text = File("src/main/assets/policy.json").readText()
        val names = Regex("\"packages\"\\s*:\\s*\\[([^\\]]*)\\]").findAll(text)
            .map { it.groupValues[1] }
            .maxBy { it.length } // the blocklist is the longest packages list
            .let { Regex("\"([^\"]+)\"").findAll(it).map { m -> m.groupValues[1] }.toList() }
        val blocked = Blocklist(names, games = true, onlyBrowser = "com.brave.browser", sites = emptyList())
        for (pkg in listOf(
            "com.google.android.gm", "com.Slack", "com.microsoft.teams", "com.whatsapp", "us.zoom.videomeetings",
            "com.google.android.apps.tachyon", "com.linkedin.android", "com.brave.browser", "com.android.vending",
            "com.google.android.gms",
        )) {
            assertNull("$pkg must be allowed", blocked.reason(pkg, isGame = false, opensAnyWebLink = pkg == "com.brave.browser"))
        }
        for (pkg in listOf(
            "com.instagram.android", "com.facebook.katana", "com.zhiliaoapp.musically", "com.snapchat.android",
            "com.twitter.android", "com.reddit.frontpage", "com.google.android.youtube", "com.discord",
            "org.telegram.messenger", "com.netflix.mediaclient", "com.amazon.avod.thirdpartyclient",
            "com.disney.disneyplus", "com.tinder", "com.bumble.app", "co.hinge.app", "com.android.chrome",
            "org.mozilla.firefox", "com.sec.android.app.sbrowser",
        )) {
            assertEquals("$pkg must be blocked", "on the blocklist", blocked.reason(pkg, isGame = false, opensAnyWebLink = false))
        }
    }
}
