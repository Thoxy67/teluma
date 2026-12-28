import java.util.Properties
import java.util.zip.ZipFile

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
val appVersion = "1.3.1"
val appVersionCode = appVersion.split('.').map { it.toInt() }.let { (major, minor, fixes) ->
    require(minor < 100 && fixes < 100) { "minor and fixes must stay under 100" }
    major * 10_000 + minor * 100 + fixes
}

// iroh (docs/iroh.md): libteluma_iroh.so, built from native/iroh (Rust) by scripts/build-iroh.sh before the JNI
// libraries are merged. Gradle property teluma.iroh: "debug" (the default, gradle.properties: debug builds only),
// "true" (release builds too), "false" (never: no Rust needed). Without the library, Iroh.available is false.
val iroh = (findProperty("teluma.iroh") as String?)?.trim() ?: "debug"
require(iroh in setOf("debug", "true", "false")) { "teluma.iroh is debug, true or false, not $iroh" }
val irohLibs = layout.buildDirectory.dir("iroh-jniLibs")
val buildIroh = tasks.register<Exec>("buildIroh") {
    group = "build"
    description = "Builds libteluma_iroh.so for every ABI (cargo-ndk)"
    commandLine("bash", rootProject.file("scripts/build-iroh.sh").path)
    inputs.dir(rootProject.file("native/iroh/src"))
    inputs.files(rootProject.file("native/iroh/Cargo.toml"), rootProject.file("native/iroh/Cargo.lock"),
        rootProject.file("native/iroh/rust-toolchain.toml"), rootProject.file("scripts/build-iroh.sh"))
    outputs.dir(irohLibs)
}
tasks.configureEach {
    if ((iroh == "true" && name.matches(Regex("merge(Debug|Release)JniLibFolders"))) || (iroh == "debug" && name == "mergeDebugJniLibFolders"))
        dependsOn(buildIroh)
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
        // -Pteluma.debugIdSuffix=.lab / .bridge: a debug build installed beside the released app (other package, other data),
        // e.g. for the iroh bench or to drive it through the debug-only bridge (docs/bridge.md)
        // -Pteluma.fast: runs as fast as a published build, to time things on a device (a debugger cannot attach)
        debug {
            (findProperty("teluma.debugIdSuffix") as String?)?.let { applicationIdSuffix = it }
            if (hasProperty("teluma.fast")) isDebuggable = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    sourceSets {
        when (iroh) {
            "true" -> getByName("main").jniLibs.directories.add(irohLibs.get().asFile.path)
            "debug" -> getByName("debug").jniLibs.directories.add(irohLibs.get().asFile.path)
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
    testOptions {
        unitTests.isReturnDefaultValues = true
        // the classes share nothing: several JVMs at once
        unitTests.all { it.maxParallelForks = (Runtime.getRuntime().availableProcessors() / 4).coerceIn(1, 6) }
        // tools/test_real_lists.sh: two lists of 100,000 titles in memory
        if (System.getenv("TELUMA_DUMP") != null) unitTests.all { it.maxHeapSize = "3g" }
    }
    lint {
        disable += setOf("UnsafeOptInUsageError", "SetTextI18n", "ClickableViewAccessibility", "DrawAllocation")
        // Decided on purpose, not oversights:
        // Typos: "TF1" is a channel name. PluralsCandidate: "%d sec", "%d Mbit", counts shown as the reference shows them.
        // UnusedQuantity: Hebrew "many" is still read by Android versions with CLDR before 42 (tools/i18n.py).
        // ViewConstructor: every view is built in code, none inflated from XML.
        // AppBundleLocaleChanges: released as APKs, never as a bundle. IconMissingDensityFolder: the TV banner is one size.
        // AndroidGradlePluginVersion: the Android plugin and Gradle go together, raised by hand.
        disable += setOf("Typos", "PluralsCandidate", "UnusedQuantity", "ViewConstructor", "AppBundleLocaleChanges",
            "IconMissingDensityFolder", "AndroidGradlePluginVersion")
    }
}

dependencies {
    val media3 = "1.11.2"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    // DASH: protected (Widevine / PlayReady / ClearKey) MPEG-DASH streams, which mpv cannot decrypt
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    // mpv 0.42.0 + FFmpeg 9.0.2
    implementation("dev.jdtech.mpv:libmpv:1.1.0")
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xno-param-assertions", "-Xno-call-assertions", "-Xno-receiver-assertions")
    }
}

// The control and audit bridge (docs/bridge.md) lives in src/debug only: a release APK must hold none of it. Checked after
// every assembleRelease (so in CI too): no bridge class or string in the dex files, no bridge asset, no bridge component.
val releaseApks = layout.buildDirectory.dir("outputs/apk/release")
val releaseManifests = layout.buildDirectory.dir("intermediates/merged_manifests/release")
val checkReleaseHasNoBridge = tasks.register("checkReleaseHasNoBridge") {
    description = "Fails when a release APK contains anything of the debug-only bridge"
    val apkDir = releaseApks.map { it.asFile }
    val manifestDir = releaseManifests.map { it.asFile }
    doLast {
        val marks = listOf("com/thoxy/teluma/bridge", "teluma_bridge_", "TelumaBridge", "com.thoxy.teluma.BRIDGE", "bridge/options.json", "NetRecorder", "bridge-crashes", "IrohLab")
        val apks = apkDir.get().listFiles { f -> f.extension == "apk" }.orEmpty()
        check(apks.isNotEmpty()) { "no release APK in ${apkDir.get()}" }
        for (apk in apks) ZipFile(apk).use { z ->
            for (e in z.entries()) {
                if (e.name.startsWith("assets/bridge/")) throw GradleException("${apk.name}: bridge asset ${e.name}")
                if (!e.name.endsWith(".dex") && e.name != "AndroidManifest.xml") continue
                val text = String(z.getInputStream(e).readBytes(), Charsets.ISO_8859_1)
                marks.firstOrNull { text.contains(it) }?.let { throw GradleException("${apk.name}: '$it' found in ${e.name}: the bridge leaked into a release build") }
            }
        }
        manifestDir.get().walkTopDown().filter { it.name == "AndroidManifest.xml" }.forEach { m ->
            if (m.readText().contains(".bridge.")) throw GradleException("$m declares a bridge component")
        }
        logger.lifecycle("checkReleaseHasNoBridge: ${apks.size} release APKs clean")
    }
}
tasks.matching { it.name == "assembleRelease" }.configureEach { finalizedBy(checkReleaseHasNoBridge) }
