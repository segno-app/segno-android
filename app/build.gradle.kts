import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing is read from outside the repo and only when present.
val releaseSigningProperties = Properties().apply {
    val file = File(System.getProperty("user.home"), ".segno-release.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

val gitBuild = io.github.segno_app.buildinfo.GitBuildInfo { args ->
    providers.exec {
        workingDir(rootDir)
        commandLine(listOf("git") + args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get()
}
fun buildLiteral(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/** The released app's id, from the project's GitHub address. The Kotlin namespace has the same name. */
val APP_ID = "io.github.segno_app.android"

android {
    namespace = "io.github.segno_app.android"
    compileSdk = 36
    buildToolsVersion = libs.versions.buildTools.get()

    defaultConfig {
        // The app "Segno" is io.github.segno_app.android; test builds pass their own id (segno.qaApplicationId) to isolate
        // device acceptance when other worktrees use the shared emulator.
        applicationId = providers.gradleProperty("segno.qaApplicationId").getOrElse(APP_ID)
        minSdk = 36
        targetSdk = 36
        testInstrumentationRunner = "io.github.segno_app.android.SegnoTestRunner"
        // gradle.properties has the version; a try build passes its own (-Psegno.versionName=…).
        versionCode = providers.gradleProperty("segno.versionCode").get().toInt()
        versionName = providers.gradleProperty("segno.versionName").get()
        buildConfigField("String", "GIT_COMMIT", buildLiteral(gitBuild.commit))
        buildConfigField("String", "GIT_DESCRIBE", buildLiteral(gitBuild.describe))
        buildConfigField("String", "GIT_TAG", buildLiteral(gitBuild.tag))
        buildConfigField("String", "GIT_COUNT", buildLiteral(gitBuild.count))
        ndk { abiFilters += "arm64-v8a" }
        // Android Auto lists every installed build with the media-browser action and car meta-data, all with the
        // same icon, and keeps a stale entry after a test build is uninstalled. Test builds (segno.qaApplicationId)
        // opt in with -Psegno.qaAuto=true; the app's own build always registers. Explicit binds (tests, Media3) still work.
        // Keyed on the resulting id: the app's own build (APP_ID) is always listed, however it is built.
        val autoListed = applicationId == APP_ID ||
            providers.gradleProperty("segno.qaAuto").orNull == "true"
        manifestPlaceholders["autoBrowseAction"] =
            if (autoListed) "android.media.browse.MediaBrowserService" else "io.github.segno_app.android.qa.MEDIA_BROWSER_NOT_LISTED"
        manifestPlaceholders["autoCarAppMetaData"] =
            if (autoListed) "com.google.android.gms.car.application" else "io.github.segno_app.android.qa.car.application.not_listed"
        // AA-3: Media3's MediaButtonReceiver enables Android's playback resumption (resume card, Bluetooth Play); it
        // makes a build a resumption candidate for SystemUI, so test builds get it only together with the Auto listing.
        manifestPlaceholders["mediaButtonReceiverEnabled"] = autoListed.toString()
        buildConfigField("boolean", "AUTO_LISTED", autoListed.toString())
    }

    buildFeatures { compose = true; buildConfig = true; resValues = true }
    signingConfigs {
        if (releaseSigningProperties.containsKey("storeFile")) {
            create("release") {
                storeFile = File(releaseSigningProperties.getProperty("storeFile"))
                storePassword = releaseSigningProperties.getProperty("storePassword")
                keyAlias = releaseSigningProperties.getProperty("keyAlias", "segno")
                keyPassword = releaseSigningProperties.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        debug {
            resValue("string", "app_name", providers.gradleProperty("segno.qaLabel").getOrElse("Segno"))
            // ADR-015 §10: no dev credentials in any build. The real-server device tests read
            // segno.qa.* at run time (instrumentation arguments from tools/common/run_instrumentation.py --qa).
        }
    }
    buildTypes.create("benchmark") {
        initWith(buildTypes.getByName("release"))
        signingConfig = signingConfigs.getByName("debug")
        matchingFallbacks += "release"
        resValue("string", "app_name", providers.gradleProperty("segno.qaLabel").getOrElse("Segno test FX-3"))
    }
    sourceSets.getByName("test").java.srcDir("../buildSrc/src/main/java")
    // Pure helpers of the device-test settings gate, unit-tested on the JVM and used by the androidTest SystemSettings.
    sourceSets.getByName("test").kotlin.directories.add("src/deviceTestShared/kotlin")
    sourceSets.getByName("androidTest").kotlin.directories.add("src/deviceTestShared/kotlin")
    sourceSets.getByName("benchmark").kotlin.directories.add("src/release/kotlin")
    // Battery diagnostics (log, counters, "Export battery log") in debug and preview builds only. A preview is a
    // release build whose versionName carries "-pre"; any other release, and benchmark, compile
    // the inline no-op stub, so no diagnostics class, string or provider ships. -Psegno.batteryLog=true|false overrides
    // the release choice.
    val batteryLogInRelease = providers.gradleProperty("segno.batteryLog").orNull?.toBoolean()
        ?: defaultConfig.versionName.orEmpty().contains("-pre")
    for ((type, on) in listOf("debug" to true, "release" to batteryLogInRelease, "benchmark" to false)) {
        sourceSets.getByName(type).kotlin.directories.add(if (on) "src/batteryLog/kotlin" else "src/batteryLogOff/kotlin")
        // MS-1: releases without the battery log get App info's "Manage space" (src/batteryLogOff/AndroidManifest.xml).
        // Not benchmark: srcFile would replace src/benchmark/AndroidManifest.xml and its <profileable>.
        if (type != "benchmark") sourceSets.getByName(type).manifest.srcFile(if (on) "src/batteryLog/AndroidManifest.xml" else "src/batteryLogOff/AndroidManifest.xml")
    }
    // BAT-1a: long synthetic tracks for the battery run (generated locally, never committed).
    sourceSets.getByName("androidTest").assets.srcDir(layout.buildDirectory.dir("generated/bat1a-assets").get().asFile)
    testOptions.unitTests.all {
        it.systemProperty("segnoQaAuto", providers.gradleProperty("segno.qaAuto").getOrElse("false"))
        it.systemProperty("releaseBuildConfig", layout.buildDirectory.file("generated/source/buildConfig/release/io/github/segno_app/android/BuildConfig.java").get().asFile.absolutePath)
        val nativeDir = System.getenv("SEGNO_CORE_LIB_DIR")
            ?: rootDir.parentFile?.resolve("segno-client/target/debug")?.takeIf { it.isDirectory }?.absolutePath
        if (nativeDir != null) {
            it.systemProperty("jna.library.path", nativeDir)
        }
        it.doFirst {
            val dir = nativeDir?.let(::File)
            val lib = dir?.let { d -> listOf("libsegno_core_ffi.dylib", "libsegno_core_ffi.so", "segno_core_ffi.dll").firstOrNull { f -> File(d, f).isFile } }
            if (lib == null) {
                throw GradleException(
                    "Missing host segno-core-ffi native library for JVM tests. " +
                        "Build it in ../segno-client (`cargo build -p segno-core-ffi`) or set SEGNO_CORE_LIB_DIR."
                )
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation(project(":store")) // STORE-0: resolves :store's Android variant (AndroidSQLiteDriver).
    implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
    testImplementation(libs.jna)
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation(libs.okhttp)
    implementation(libs.androidx.activity.compose)
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-process:2.10.0")
    implementation("androidx.compose.material:material-icons-extended")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.datastore.preferences) // DB-4: settings
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    compileOnly("org.checkerframework:checker-qual:3.49.0")
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    testImplementation("org.json:json:20240303") // the stored sign-in JSON (android.jar only has stubs).
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation(testFixtures(project(":core")))
    androidTestImplementation(testFixtures(project(":core")))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.okhttp)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // A11Y-1: Compose's accessibility checks (ATF) in the per-screen semantics test; test-only, Apache-2.0.
    androidTestImplementation("androidx.compose.ui:ui-test-junit4-accessibility")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// Fail loudly if the cross-compiled Android segno-core-ffi library has not been staged before packaging.
val verifySegnoCoreNativeLib = tasks.register("verifySegnoCoreNativeLib") {
    val soFile = file("src/main/jniLibs/arm64-v8a/libsegno_core_ffi.so")
    doLast {
        if (!soFile.isFile || soFile.length() == 0L) {
            throw GradleException(
                "Missing required native library ${soFile.path}. " +
                    "Run scripts/build-segno-core.sh (requires ../segno-client, Rust aarch64-linux-android target, and Android NDK) before assembling the APK."
            )
        }
    }
}
tasks.matching { it.name == "mergeDebugNativeLibs" || it.name == "mergeReleaseNativeLibs" || it.name == "mergeBenchmarkNativeLibs" }
    .configureEach { dependsOn(verifySegnoCoreNativeLib) }

// The JVM regression reads the generated release source, never the debug credentials.
tasks.matching { it.name == "testDebugUnitTest" }.configureEach { dependsOn("generateReleaseBuildConfig") }

// Input inventory for tools/fx-3/generate-notices.py; never includes developer properties.
tasks.register("licenceInventory") {
    val runtime = configurations.named("releaseRuntimeClasspath")
    val destination = layout.buildDirectory.file("licences/runtime-artifacts.txt")
    doLast {
        val output = destination.get().asFile
        output.parentFile.mkdirs()
        // Libraries only: the project's own modules need no notice.
        val libraries = runtime.get().incoming.artifactView { componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier } }
        output.writeText(libraries.artifacts.map { "${it.id.componentIdentifier.displayName}|${it.file.absolutePath}" }.sorted().joinToString("\n"))
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
    variant.outputs.forEach { it.versionCode.set(gitBuild.debugVersionCode(3)) }
}
