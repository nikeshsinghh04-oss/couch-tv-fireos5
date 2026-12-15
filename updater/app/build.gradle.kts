plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// versionCode = the GitHub Actions run number, so every published build is newer than the last.
val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "dev.nik.tvupdater"
    compileSdk = 34
    defaultConfig {
        applicationId = "dev.nik.tvupdater"
        minSdk = 22          // Fire TV Stick 2nd gen, Fire OS 5 (Android 5.1)
        targetSdk = 28       // Fire OS 7 is Android 9; no newer background limits needed
        versionCode = runNumber
        versionName = "1.0.$runNumber"
    }
    buildFeatures { buildConfig = true }
    // Same key as the Fire OS 5 couch-tv build (FO5_KEYSTORE secret, debug-style alias).
    val fixedKey = System.getenv("COUCHTV_KEYSTORE")?.let { file(it) }?.takeIf { it.isFile }
    signingConfigs {
        if (fixedKey != null) create("fixed") {
            storeFile = fixedKey
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false   // libadb and BouncyCastle use reflection
            signingConfig = signingConfigs.findByName("fixed") ?: signingConfigs.getByName("debug")
        }
    }
    lint { checkOnly += setOf("NewApi"); abortOnError = true; checkReleaseBuilds = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources { excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/*.kotlin_module") } }
}

dependencies {
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
