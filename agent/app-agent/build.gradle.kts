plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.parentguard.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.parentguard.agent"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        // Relay settings come from Gradle properties or environment variables, never from source control.
        // See README "Relay setup". Empty values build fine, but the app then refuses to pair.
        fun relaySetting(property: String, env: String): String =
            ((project.findProperty(property) as String?) ?: System.getenv(env) ?: "").trim().replace("\"", "").replace("\\", "")
        buildConfigField("String", "RELAY_DB_URL", "\"${relaySetting("parentguard.firebaseDbUrl", "PARENTGUARD_FIREBASE_DB_URL")}\"")
        buildConfigField("String", "RELAY_API_KEY", "\"${relaySetting("parentguard.firebaseApiKey", "PARENTGUARD_FIREBASE_API_KEY")}\"")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        // The first lint run on this project has no baseline, so general findings are reported (see the lint
        // artifact in CI) but do not stop the build. The security checks listed in the workflow DO stop it.
        abortOnError = false
        xmlReport = true
        htmlReport = true
        checkDependencies = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":core:core-protocol"))
    implementation(project(":core:core-crypto"))
    implementation(project(":core:core-network"))
    implementation(project(":agent:agent-domain"))
    implementation(project(":agent:agent-data"))
    implementation(project(":agent:agent-collectors"))
    implementation(project(":agent:agent-telecom-optin"))
    implementation(project(":agent:agent-sync"))

    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // QR scanning for the pairing ceremony
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
