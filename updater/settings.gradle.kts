pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // libadb-android (the same ADB library couch-tv uses) is published on JitPack only.
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "tv-updater"
include(":app")
