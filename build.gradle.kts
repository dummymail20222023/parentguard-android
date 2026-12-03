plugins {
    id("com.android.application") version "8.7.2" apply false
    id("com.android.library") version "8.7.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}

// CI Static Verification Task
tasks.register("verifyPrivacyAndManifestInvariants") {
    group = "verification"
    description = "Verifies manifest and source invariants for ParentGuard build."
    doLast {
        val forbiddenPermissions = listOf(
            "android.permission.BIND_DEVICE_ADMIN",
            "android.permission.BIND_ACCESSIBILITY_SERVICE",
            "android.permission.QUERY_ALL_PACKAGES",
            "android.permission.RECORD_AUDIO",
            "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_BACKGROUND_LOCATION",
            "android.permission.FOREGROUND_SERVICE_LOCATION",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.READ_MEDIA_AUDIO",
            "android.permission.RECEIVE_SMS"
        )
        val forbiddenSourcePatterns = listOf(
            "setComponentEnabledSetting" to "icon-hiding API",
            "LocationManager" to "location collection (out of scope)",
            "Telephony.Sms.BODY" to "SMS body collection (out of scope)",
            "MediaStore.Audio" to "call-recording collection (out of scope)",
            "latest_telemetry" to "plaintext telemetry node (telemetry must be an E2EE envelope)",
            "-default-rtdb" to "hard-coded Firebase URL (relay settings must come from build config)",
            "DEFAULT_FIREBASE_AUTH_SECRET" to "database secret in the client (use Firebase Auth ID tokens)",
            "family_001" to "shared default family id",
            "associateWith { ConsentGrantState.ACTIVE_GRANTED }" to "consent defaulting to granted (modules must start NOT_CONFIGURED)",
            // Anything that weakens transport security or hides the app is rejected outright.
            "X509TrustManager" to "custom certificate trust (TLS must use the system defaults)",
            "HostnameVerifier" to "custom hostname verification (TLS must use the system defaults)",
            "Runtime.getRuntime().exec" to "shell execution"
        )
        fileTree(rootDir) {
            include("**/src/main/**/*.kt")
            exclude("**/build/**")
        }.forEach { src ->
            val text = src.readText()
            forbiddenSourcePatterns.forEach { (pattern, why) ->
                if (text.contains(pattern)) {
                    throw GradleException("VIOLATION: $why ('$pattern') found in ${src.path}")
                }
            }
        }
        val manifests = fileTree(rootDir) { include("**/src/main/AndroidManifest.xml") }
        manifests.forEach { manifestFile ->
            val content = manifestFile.readText()
            forbiddenPermissions.forEach { perm ->
                if (content.contains(perm)) {
                    throw GradleException("VIOLATION: Forbidden permission '$perm' found in ${manifestFile.path}")
                }
            }
            // Manifest hardening, per manifest.
            if (!content.contains("android:allowBackup=\"false\"")) {
                throw GradleException("VIOLATION: android:allowBackup must be false in ${manifestFile.path}")
            }
            if (content.contains("usesCleartextTraffic=\"true\"")) {
                throw GradleException("VIOLATION: cleartext traffic enabled in ${manifestFile.path}")
            }
            if (!content.contains("android:networkSecurityConfig")) {
                throw GradleException("VIOLATION: no networkSecurityConfig in ${manifestFile.path}")
            }
            // An exported service or receiver must be protected by a permission (the system bind permission, for example).
            Regex("<(service|receiver)\\b[^>]*>").findAll(content).forEach { match ->
                val tag = match.value
                if (tag.contains("android:exported=\"true\"") && !tag.contains("android:permission=")) {
                    throw GradleException("VIOLATION: exported component without a permission in ${manifestFile.path}: ${tag.take(120)}")
                }
            }
            // The child's app declares itself as a monitoring tool to the system.
            if (manifestFile.invariantSeparatorsPath.contains("app-agent") &&
                !content.contains("android.app.PROPERTY_IS_MONITORING_TOOL")) {
                throw GradleException("VIOLATION: agent manifest must declare PROPERTY_IS_MONITORING_TOOL")
            }
        }
        // Network security configs: no cleartext, and no trust in user-installed certificates.
        fileTree(rootDir) {
            include("**/res/xml/network_security_config.xml")
            exclude("**/build/**")
        }.forEach { cfg ->
            val xml = cfg.readText()
            if (xml.contains("cleartextTrafficPermitted=\"true\"") || xml.contains("src=\"user\"")) {
                throw GradleException("VIOLATION: weakened network security config in ${cfg.path}")
            }
        }
        // The tests that guard these invariants must not be silently deleted.
        listOf(
            "core/core-crypto/src/test",
            "agent/agent-domain/src/test",
            "agent/agent-data/src/test",
            "core/core-network/src/test",
            "monitor/monitor-domain/src/test"
        ).forEach { dir ->
            val hasTests = File(rootDir, dir).walkTopDown().any { it.isFile && it.name.endsWith("Test.kt") }
            if (!hasTests) throw GradleException("VIOLATION: expected unit tests are missing under $dir")
        }
        // The relay rules must exist and must never open any path to everyone.
        val rulesFile = File(rootDir, "database.rules.json")
        if (!rulesFile.exists()) {
            throw GradleException("VIOLATION: database.rules.json (relay access rules) is missing")
        }
        val rules = rulesFile.readText().replace(Regex("\\s+"), "")
        listOf("\".read\":true", "\".write\":true").forEach { open ->
            if (rules.contains(open)) {
                throw GradleException("VIOLATION: database.rules.json grants public access ($open)")
            }
        }
        if (!rules.contains("auth!=null")) {
            throw GradleException("VIOLATION: database.rules.json does not require authentication")
        }
        println("SUCCESS: All ParentGuard build invariants verified.")
    }
}
