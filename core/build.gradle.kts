plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(libs.okhttp)
    implementation(project(":store")) // STORE-0: resolves :store's JVM variant.
    implementation(libs.kotlinx.serialization.json)
    compileOnly(libs.jna)
    testFixturesImplementation(libs.mockwebserver)
    testFixturesImplementation(libs.okhttp.tls) // LG-1: an https endpoint with an untrusted certificate.
    testFixturesImplementation(libs.kotlinx.serialization.json)
    testFixturesImplementation(project(":store")) // DB-1: the cache index of test caches (TestCacheIndex).
    testFixturesImplementation(libs.androidx.sqlite.bundled)
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.jna)
    testImplementation(libs.androidx.sqlite.bundled)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.json:json:20240303") // Read the Swift golden manifest in JVM tests.
    testImplementation(libs.okhttp)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.okhttp.tls)
}

tasks.withType<Test>().configureEach {
    // Allow JVM tests to load the host-built libsegno_core_ffi.{dylib,so,dll} from the sibling segno-client checkout or SEGNO_CORE_LIB_DIR.
    val nativeDir = System.getenv("SEGNO_CORE_LIB_DIR")
        ?: rootDir.parentFile?.resolve("segno-client/target/debug")?.takeIf { it.isDirectory }?.absolutePath
    if (nativeDir != null) {
        systemProperty("jna.library.path", nativeDir)
    }
    doFirst {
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
