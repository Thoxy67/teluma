import java.util.Properties

plugins {
    id("com.android.application")
}

// The release key: from the environment (Forgejo workflow) or keystore.properties (your machine, not in git).
// Without one, the release is signed with the debug key so it still installs (but not over a released copy).
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}
fun signing(env: String, prop: String): String? = System.getenv(env)?.takeIf { it.isNotBlank() } ?: keystoreProps.getProperty(prop)
val releaseStore = signing("SIGNING_STORE_FILE", "storeFile")?.let { file(it) }?.takeIf { it.isFile }
val releasePassword = signing("SIGNING_STORE_PASSWORD", "storePassword")
    ?: keystoreProps.getProperty("storePasswordFile")?.let { file(it) }?.takeIf { it.isFile }?.readText()?.trim()

// Only two libraries: Media3 ExoPlayer (+ HLS) and libmpv. Everything else (UI, lists, EPG grid,
// image cache, database, M3U/Xtream/XMLTV parsers, HTTP) uses what Android already ships.
// The version, major.minor.fixes (semantic versioning): a release is the tag v<appVersion>. versionCode comes from it
// (1.2.3 -> 10203), so it always grows with the version; minor and fixes stay under 100.
val appVersion = "1.1.3"
val appVersionCode = appVersion.split('.').map { it.toInt() }.let { (major, minor, fixes) ->
    require(minor < 100 && fixes < 100) { "minor and fixes must stay under 100" }
    major * 10_000 + minor * 100 + fixes
}

android {
    namespace = "com.thoxy.teluma"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.thoxy.teluma"
        minSdk = 26 // libmpv needs Android 8
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersion
    }

    signingConfigs {
        if (releaseStore != null && releasePassword != null) create("release") {
            storeFile = releaseStore
            storePassword = releasePassword
            keyAlias = signing("SIGNING_KEY_ALIAS", "keyAlias") ?: "teluma"
            keyPassword = releasePassword
        }
    }

    // libmpv + ffmpeg are ~30 MB per ABI: one APK per ABI keeps each download small. All of them carry the same
    // versionCode (a device only ever installs one); releases name them teluma-<versionName>-<versionCode>-<abi>.apk.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = true // plus one APK holding every ABI, for sideloading when the device is unknown
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources { excludes += setOf("META-INF/**", "kotlin/**", "DebugProbesKt.bin") }
        // native libs compressed in the APK (mpv + ffmpeg are 95 % of it): about half the download and update size;
        // Android extracts them once at install
        jniLibs {
            useLegacyPackaging = true
            // the libmpv / ffmpeg libraries come already stripped: no NDK pass (and no "unable to strip" warning)
            keepDebugSymbols += "**/*.so"
        }
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    lint {
        disable += setOf("UnsafeOptInUsageError", "SetTextI18n", "ClickableViewAccessibility", "DrawAllocation")
        // Decided on purpose, not oversights:
        // Typos: "TF1" is a channel name. PluralsCandidate: "%d sec", "%d Mbit", counts shown as the reference shows them.
        // UnusedQuantity: Hebrew "many" is still read by Android versions with CLDR before 42 (tools/i18n.py).
        // ViewConstructor: every view is built in code, none inflated from XML.
        // AppBundleLocaleChanges: released as APKs, never as a bundle. IconMissingDensityFolder: the TV banner is one size.
        // AndroidGradlePluginVersion: Gradle is pinned with the CI cache (.forgejo/workflows/build.yml), raised by hand.
        disable += setOf("Typos", "PluralsCandidate", "UnusedQuantity", "ViewConstructor", "AppBundleLocaleChanges",
            "IconMissingDensityFolder", "AndroidGradlePluginVersion")
    }
}

dependencies {
    val media3 = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    // DASH: protected (Widevine / PlayReady / ClearKey) MPEG-DASH streams, which mpv cannot decrypt
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("dev.jdtech.mpv:libmpv:1.1.0")
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xno-param-assertions", "-Xno-call-assertions", "-Xno-receiver-assertions")
    }
}
