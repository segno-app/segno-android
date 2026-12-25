// OF-1 library.db: Room KMP (JVM + Android) with KSP, confined to this module (OF-1 §5, STORE-0).
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

// The exported schema of the database version is committed. DB-1: no destructive fallback; every new version gets a real
// migration and a test.
room { schemaDirectory("$projectDir/schemas") }

kotlin {
    jvmToolchain(17)
    jvm()
    android {
        namespace = "io.github.segno_app.store"
        compileSdk = 36
        minSdk = 36
    }
    sourceSets {
        commonMain.dependencies {
            api(libs.androidx.room.runtime)
            api(libs.kotlinx.coroutines.core)
        }
        getByName("jvmTest").dependencies {
            implementation(kotlin("test-junit"))
            implementation(libs.junit)
            implementation(libs.androidx.sqlite.bundled)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

dependencies {
    add("kspJvm", libs.androidx.room.compiler)
    add("kspAndroid", libs.androidx.room.compiler)
}
