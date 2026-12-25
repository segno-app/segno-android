package io.github.segno_app.android

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** The generated release BuildConfig, read as text: no development credentials and no server built in (§12.1). */
class ReleaseBuildConfigTest {
    private val source by lazy { File(requireNotNull(System.getProperty("releaseBuildConfig"))).readText() }

    @Test fun releaseHasNoDevCredentialFields() {
        assertTrue(source.contains("class BuildConfig"))
        assertFalse(source.contains("QA_"))
        assertFalse(source.contains("segno.qa."))
        assertFalse(source.contains("segnoQa"))
    }

    /** The server and the sign-in come from the sign-in screen only. */
    @Test fun releaseCarriesNoServer() {
        assertFalse(source.contains("SEGNO_URL"))
        assertFalse(source.contains("SEGNO_TOKEN"))
    }
}
