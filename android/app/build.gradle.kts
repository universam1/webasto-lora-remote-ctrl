import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.21"
    id("com.google.devtools.ksp") version "2.1.21-2.0.2"
}

repositories {
    google()
    mavenCentral()
}

// The version comes from the git tag vX.Y.Z, like FW_VERSION (tools/fw_version.py): -PappVersion=2.3.0 or 2.3.0-4-gabc1234.
// versionCode is major * 1000000 + minor * 1000 + patch of the leading triple, at least 1.
val appVersion = (findProperty("appVersion") as String?)?.takeIf { it.isNotBlank() } ?: "0.0.0-dev"
val appVersionCode = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)").find(appVersion)
    ?.destructured?.let { (a, b, c) -> (a.toInt() * 1_000_000 + b.toInt() * 1_000 + c.toInt()).coerceAtLeast(1) } ?: 1

android {
    namespace = "dev.webasto.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.webasto.app"
        minSdk = 33
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersion
    }

    // Release signing comes from the environment (CI secrets); without a keystore the release APK stays unsigned.
    val keystore = System.getenv("ANDROID_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            if (keystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions { unitTests.isReturnDefaultValues = true }

    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":protocol"))
    implementation(project(":logbook"))

    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation("androidx.room:room-runtime:2.7.2")
    implementation("androidx.room:room-ktx:2.7.2")
    ksp("androidx.room:room-compiler:2.7.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.json:json:20240303")
    testImplementation(kotlin("test-junit"))
}
