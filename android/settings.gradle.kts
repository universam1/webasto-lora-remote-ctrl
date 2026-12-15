pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("com.android.application") version "8.13.0"
        id("org.jetbrains.kotlin.android") version "2.1.21"
    }
}

rootProject.name = "webasto-android"
include(":protocol")
include(":logbook")
// The spike app needs the Android SDK; the gradle:8 image used by build.sh has none.
if (System.getenv("ANDROID_HOME") != null) include(":spike")
if (System.getenv("ANDROID_HOME") != null) include(":app")
