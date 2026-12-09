package com.odysseus.policy

import com.odysseus.BuildConfig

/**
 * Used only when policy.json cannot be read and no earlier copy was ever read on this phone. It
 * keeps the phone locked the same way with a shorter blocklist: Samsung's apps hidden, the big
 * feed and short-video apps removed, Brave the only browser, breaks on. Debug mode follows the build.
 */
internal object FallbackPolicy {
    val policy = Policy(
        version = 0,
        debugMode = BuildConfig.DEBUG,
        grayscaleIcons = true,
        animations = true,
        samsungApps = SamsungApps(
            families = listOf("com.samsung.*", "com.sec.*"),
            keep = setOf("com.sec.android.app.camera"),
            untilReplaced = mapOf(
                "com.samsung.android.dialer" to listOf("default:dialer"),
                "com.samsung.android.messaging" to listOf("default:sms"),
                "com.samsung.android.app.contacts" to listOf("com.google.android.contacts"),
                "com.sec.android.app.clockpackage" to listOf("com.google.android.deskclock"),
                "com.samsung.android.calendar" to listOf("com.google.android.calendar"),
                "com.sec.android.app.myfiles" to listOf("com.google.android.apps.nbu.files"),
            ),
            needs = mapOf(
                "com.sec.android.app.camera" to listOf("com.sec.android.gallery3d"),
                "com.samsung.android.dialer" to listOf("com.samsung.android.app.contacts"),
            ),
            alsoHide = setOf("com.samsung.android.bixby.agent", "com.samsung.android.app.spage"),
        ),
        blocked = Blocklist(
            packages = listOf(
                "com.instagram.*", "com.facebook.*", "com.twitter.android", "com.snapchat.android",
                "com.reddit.frontpage", "com.zhiliaoapp.musically", "com.ss.android.ugc.*",
                "com.google.android.youtube", "com.google.android.googlequicksearchbox", "com.netflix.mediaclient",
                "com.android.chrome", "com.sec.android.app.sbrowser", "com.sec.android.app.samsungapps",
            ),
            games = true,
            onlyBrowser = "com.brave.browser",
            sites = listOf("instagram.com", "facebook.com", "x.com", "twitter.com", "reddit.com", "tiktok.com", "youtube.com"),
        ),
        breaks = Breaks(
            enabled = true,
            useMinutes = 25,
            breakMinutes = 5,
            resetAfterMinutes = 5,
            exempt = setOf(
                "com.android.settings", "com.android.vending", "com.google.android.gms", "com.google.android.apps.maps",
                "com.google.android.dialer", "com.samsung.android.dialer", "com.google.android.apps.messaging",
                "com.samsung.android.messaging", "com.sec.android.app.camera",
            ),
        ),
        restrictions = listOf(
            "no_config_vpn", "disallow_config_private_dns", "no_network_reset", "no_add_user", "no_add_managed_profile",
            "no_add_clone_profile", "no_add_private_profile", "no_install_unknown_sources", "no_install_unknown_sources_globally",
        ),
        restrictionsOutsideDebug = listOf("no_debugging_features", "no_factory_reset", "no_safe_boot"),
    )
}
