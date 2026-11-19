package com.rajadi.lockdown.policy

import com.rajadi.lockdown.BuildConfig

/**
 * Used only when policy.json cannot be read and no earlier copy was ever read on this phone: the
 * phone still calls, texts and rings its alarms, and stays locked. Every other app is hidden.
 * The system lists match policy.json so the phone keeps working; debug mode follows the build.
 */
internal object FallbackPolicy {
    /** Short names are under android.permission; full names (voicemail) are kept as they are. */
    private fun perms(vararg names: String): Set<String> =
        names.map { if ('.' in it) it else "android.permission.$it" }.toSet()

    private fun app(role: String, label: String, packages: List<String>, find: List<String>, support: List<String>, permissions: Set<String>) =
        AppRule(role, label, packages, find, support, permissions, internet = false, internetPackages = emptySet(), showOnHome = true)

    val policy = Policy(
        version = 0,
        debugMode = BuildConfig.DEBUG,
        lockTask = true,
        grayscaleIcons = true,
        animations = true,
        radios = Radios(wifi = WifiMode.SAVED, bluetooth = BluetoothMode.SAFE_LIST, nfc = true, location = true),
        usb = Usb(fileTransfer = false, drives = false),
        apps = listOf(
            app(
                "phone", "Phone",
                listOf("com.samsung.android.dialer", "com.google.android.dialer", "com.android.dialer"),
                listOf("default:dialer"),
                listOf("com.samsung.android.incallui", "com.android.server.telecom"),
                perms(
                    "CALL_PHONE", "READ_PHONE_STATE", "READ_PHONE_NUMBERS", "ANSWER_PHONE_CALLS",
                    "com.android.voicemail.permission.ADD_VOICEMAIL", "USE_SIP", "ACCEPT_HANDOVER", "READ_CALL_LOG",
                    "WRITE_CALL_LOG", "PROCESS_OUTGOING_CALLS", "SEND_SMS", "RECEIVE_SMS", "READ_SMS", "RECEIVE_MMS",
                    "RECEIVE_WAP_PUSH", "READ_CELL_BROADCASTS", "READ_CONTACTS", "WRITE_CONTACTS", "GET_ACCOUNTS",
                    "RECORD_AUDIO", "BLUETOOTH_CONNECT", "POST_NOTIFICATIONS",
                ),
            ),
            app(
                "messages", "Messages",
                listOf("com.samsung.android.messaging", "com.google.android.apps.messaging", "com.android.messaging"),
                listOf("default:sms", "category:android.intent.category.APP_MESSAGING"),
                emptyList(),
                perms(
                    "SEND_SMS", "RECEIVE_SMS", "READ_SMS", "RECEIVE_MMS", "RECEIVE_WAP_PUSH", "READ_CELL_BROADCASTS",
                    "CALL_PHONE", "READ_PHONE_STATE", "READ_PHONE_NUMBERS", "ANSWER_PHONE_CALLS",
                    "com.android.voicemail.permission.ADD_VOICEMAIL", "READ_CALL_LOG", "WRITE_CALL_LOG",
                    "READ_CONTACTS", "WRITE_CONTACTS", "GET_ACCOUNTS", "POST_NOTIFICATIONS",
                ),
            ),
            app(
                "contacts", "Contacts",
                listOf("com.samsung.android.app.contacts", "com.google.android.contacts", "com.android.contacts"),
                listOf("category:android.intent.category.APP_CONTACTS"),
                emptyList(),
                perms(
                    "READ_CONTACTS", "WRITE_CONTACTS", "GET_ACCOUNTS", "CALL_PHONE", "READ_PHONE_STATE",
                    "READ_PHONE_NUMBERS", "READ_CALL_LOG", "WRITE_CALL_LOG", "POST_NOTIFICATIONS",
                ),
            ),
            app(
                "clock", "Clock",
                listOf("com.sec.android.app.clockpackage", "com.google.android.deskclock", "com.android.deskclock"),
                listOf("action:android.intent.action.SHOW_ALARMS"),
                emptyList(),
                perms("POST_NOTIFICATIONS"),
            ),
        ),
        keepEnabled = setOf(
            "com.android.settings", "com.sec.android.app.launcher", "com.google.android.apps.nexuslauncher",
            "com.android.launcher3", "com.google.android.gms", "com.google.android.gsf", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.samsung.android.honeyboard", "com.google.android.inputmethod.latin",
            "com.android.phone", "com.android.server.telecom", "com.android.providers.telephony", "com.android.providers.contacts",
            "com.android.providers.media", "com.android.providers.media.module", "com.google.android.providers.media.module",
            "com.android.documentsui", "com.google.android.documentsui", "com.android.emergency", "com.samsung.android.emergency",
            "com.android.cellbroadcastreceiver", "com.google.android.cellbroadcastreceiver",
            "com.android.cellbroadcastreceiver.module", "com.google.android.cellbroadcastreceiver.module",
        ),
        alwaysHide = emptySet(),
        lockTaskExtras = listOf(
            "android", "com.android.intentresolver", "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.phone", "com.android.server.telecom", "com.android.documentsui", "com.google.android.documentsui",
            "com.android.providers.media", "com.android.soundpicker", "com.google.android.soundpicker",
            "com.android.cellbroadcastreceiver", "com.google.android.cellbroadcastreceiver",
            "com.android.cellbroadcastreceiver.module", "com.google.android.cellbroadcastreceiver.module",
            "com.android.emergency", "com.samsung.android.emergency",
        ),
        sensorPermissions = perms(
            "CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "ACCESS_BACKGROUND_LOCATION",
            "BODY_SENSORS", "BODY_SENSORS_BACKGROUND", "ACTIVITY_RECOGNITION", "NEARBY_WIFI_DEVICES", "BLUETOOTH_SCAN",
            "BLUETOOTH_CONNECT", "BLUETOOTH_ADVERTISE", "UWB_RANGING",
        ),
        sensorExceptions = setOf(
            "android", "com.android.systemui", "com.google.android.gms", "com.android.phone", "com.android.server.telecom",
            "com.android.emergency", "com.samsung.android.emergency", "com.samsung.android.location", "com.sec.location.nsflp2",
            "com.android.location.fused", "com.android.bluetooth",
        ),
        restrictions = listOf(
            "no_uninstall_apps", "no_control_apps", "no_add_user", "no_add_managed_profile", "no_add_clone_profile",
            "no_add_private_profile", "no_modify_accounts", "no_config_vpn", "disallow_config_private_dns",
            "no_config_date_time", "no_network_reset", "no_config_mobile_networks", "no_config_tethering",
            "no_config_credentials", "no_create_windows", "no_content_capture", "no_content_suggestions",
            "no_assist_content", "no_autofill", "no_printing", "no_grant_admin", "disallow_config_default_apps",
            "no_ultra_wideband_radio", "no_fun",
        ),
        restrictionsOutsideDebug = listOf("no_debugging_features", "no_factory_reset", "no_safe_boot"),
        maintenance = Maintenance(
            minutes = emptyMap(),
            wifiJoinHelpers = listOf("com.google.android.captiveportallogin", "com.android.captiveportallogin"),
            usbTransferHelpers = listOf("com.samsung.android.MtpApplication"),
        ),
    )
}
