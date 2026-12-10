import groovy.json.JsonSlurper
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.odysseus"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.odysseus"
        // Android 13. Covers the Galaxy F22 (test phone) and the Galaxy S23 FE (Android 16).
        minSdk = 33
        targetSdk = 36
        // Google Play needs a higher number for every upload. The release workflow sets it from the
        // GitHub run; builds on this PC stay at 1.
        val build = System.getenv("ODYSSEUS_VERSION_CODE")?.toIntOrNull() ?: 1
        versionCode = build
        versionName = "0.1.$build"
    }

    // The upload key for Google Play. The release workflow writes it from GitHub secrets and passes
    // its path and passwords in these variables; it never lives in the repo.
    val uploadKey = System.getenv("ODYSSEUS_UPLOAD_STORE_FILE")?.let { file(it) }?.takeIf { it.isFile }
    signingConfigs {
        if (uploadKey != null) {
            create("upload") {
                storeFile = uploadKey
                storePassword = System.getenv("ODYSSEUS_UPLOAD_STORE_PASSWORD")
                keyAlias = System.getenv("ODYSSEUS_UPLOAD_KEY_ALIAS")
                keyPassword = System.getenv("ODYSSEUS_UPLOAD_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // The build for the real phone. R8 strips unused code and optimizes the rest: screens
            // built with Compose run several times faster than in a debug build.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // On GitHub: signed with the upload key, for Google Play. On this PC: signed with this
            // PC's own key (~/.android/debug.keystore), the same one the test builds use, so a
            // release build installs over a test build in place.
            signingConfig = signingConfigs.findByName("upload") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    testImplementation(libs.junit)
}

// ------------------------------------------------------------------ policy check
// Odysseus reads policy.json every time it starts. A bad edit fails the build here, not the phone:
// strict JSON, plus the value rules Odysseus's own parser enforces. Runs before every build.
// To try another file: gradlew.bat :app:checkPolicy -PpolicyFile=C:\path\to\copy.json
val checkPolicy by tasks.registering {
    description = "Checks src/main/assets/policy.json before every build."
    val policyFile = file(providers.gradleProperty("policyFile").getOrElse("src/main/assets/policy.json"))
    inputs.file(policyFile)
    doLast {
        val problems = policyProblems(policyFile.readText())
        if (problems.isNotEmpty()) {
            throw GradleException("${policyFile.path} is not a valid Odysseus policy:\n  " + problems.joinToString("\n  "))
        }
    }
}
tasks.named("preBuild") { dependsOn(checkPolicy) }

fun policyProblems(text: String): List<String> {
    // JsonSlurper accepts a comma right before } (tested), and Android's parser turns either kind
    // into a crash or an empty entry, so that is checked here first.
    trailingCommaLine(text)?.let { return listOf("a comma right before ] or } on line $it") }
    val root = try {
        JsonSlurper().parseText(text)
    } catch (e: Exception) {
        return listOf("not valid JSON: " + (e.message ?: e.javaClass.simpleName).lineSequence().first())
    }
    if (root !is Map<*, *>) return listOf("the file must be one object { ... }")
    val problems = mutableListOf<String>()
    fun booleanIfPresent(map: Map<*, *>, key: String, where: String) {
        val value = map[key]
        if (value != null && value !is Boolean) problems += "$where$key must be true or false, not $value"
    }
    fun namesIfPresent(map: Map<*, *>, key: String, where: String) {
        val value = map[key] ?: return
        if (value !is List<*> || value.any { it !is String }) problems += "$where$key must be a list of names in quotes"
    }
    listOf("debugMode", "grayscaleIcons", "animations").forEach { booleanIfPresent(root, it, "") }
    fun familiesIfPresent(map: Map<*, *>, key: String, where: String) {
        (map[key] as? List<*>)?.filterIsInstance<String>()?.forEach { name ->
            // Only a whole family can be matched: "com.facebook.*", never "com.face*" or "*.facebook".
            if ('*' in name && (!name.endsWith(".*") || name.dropLast(2).contains('*'))) {
                problems += "$where$key: \"$name\" can only end in .* (a whole family of packages)"
            }
        }
    }
    fun listsIfPresent(map: Map<*, *>, key: String, where: String) {
        val value = map[key] ?: return
        if (value !is Map<*, *> || value.values.any { v -> v !is List<*> || v.any { it !is String } }) {
            problems += "$where$key must be an object of lists: { \"package\": [\"name\", ...] }"
        }
    }
    when (val samsung = root["samsungApps"]) {
        null -> Unit
        !is Map<*, *> -> problems += "samsungApps must be an object { ... }"
        else -> {
            listOf("families", "keep", "alsoHide").forEach { namesIfPresent(samsung, it, "samsungApps.") }
            familiesIfPresent(samsung, "families", "samsungApps.")
            listOf("untilReplaced", "needs").forEach { listsIfPresent(samsung, it, "samsungApps.") }
        }
    }
    listOf("restrictions", "restrictionsOutsideDebug").forEach { namesIfPresent(root, it, "") }
    when (val blocked = root["blocked"]) {
        null -> Unit
        !is Map<*, *> -> problems += "blocked must be an object { ... }"
        else -> {
            listOf("packages", "sites").forEach { namesIfPresent(blocked, it, "blocked.") }
            booleanIfPresent(blocked, "games", "blocked.")
            val browser = blocked["onlyBrowser"]
            if (browser != null && browser !is String) problems += "blocked.onlyBrowser must be a package name in quotes"
            familiesIfPresent(blocked, "packages", "blocked.")
        }
    }
    when (val breaks = root["breaks"]) {
        null -> Unit
        !is Map<*, *> -> problems += "breaks must be an object { ... }"
        else -> {
            booleanIfPresent(breaks, "enabled", "breaks.")
            namesIfPresent(breaks, "exempt", "breaks.")
            listOf("useMinutes", "breakMinutes", "resetAfterMinutes").forEach { key ->
                val value = breaks[key]
                if (value != null && (value !is Int || value !in 1..1440)) problems += "breaks.$key must be a whole number of minutes from 1 to 1440, not $value"
            }
        }
    }
    return problems
}

/** The line of a comma that comes right before ] or } (outside quoted text), or null if there is none. */
fun trailingCommaLine(text: String): Int? {
    var inString = false
    var escaped = false
    var comma = -1
    for ((i, c) in text.withIndex()) {
        if (inString) {
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> inString = false
            }
            continue
        }
        when {
            c == '"' -> {
                inString = true
                comma = -1
            }
            c == ',' -> comma = i
            c == ']' || c == '}' -> if (comma >= 0) return text.substring(0, comma).count { it == '\n' } + 1
            !c.isWhitespace() -> comma = -1
        }
    }
    return null
}
