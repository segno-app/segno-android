package io.github.segno_app.benchmark

import androidx.benchmark.macro.*
import androidx.benchmark.macro.junit4.*
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import io.github.segno_app.core.testing.FakeSegnoServer
import org.junit.*

/** Synthetic loopback library stays alive in the separate test process across cold launches. */
class PlatformBenchmark {
    @get:Rule val benchmark = MacrobenchmarkRule()
    private val args get() = InstrumentationRegistry.getArguments()
    private val pkg get() = args.getString("targetPackage") ?: "io.github.segno_app.android.fx3"
    private val device get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private lateinit var server: FakeSegnoServer

    @Before fun setUp() {
        // `pm clear` below must never reach the production app (or any other package).
        require(pkg != "io.github.segno_app.android" && pkg.startsWith("io.github.segno_app.android.")) { "Refusing target package $pkg" }
        server = FakeSegnoServer()
        server.albumList = FakeSegnoServer.generatedAlbums(2000)
        device.executeShellCommand("pm clear $pkg")
        device.executeShellCommand("pm grant $pkg android.permission.POST_NOTIFICATIONS")
        device.executeShellCommand("am start -W -n $pkg/io.github.segno_app.android.MainActivity")
        val fields = device.wait(Until.findObjects(By.clazz("android.widget.EditText")), 15000)
        check(fields != null && fields.size == 3) { "Login fields missing" }
        listOf(server.baseUrl, "synthetic", "synthetic-password").forEachIndexed { index, value ->
            val field = device.findObjects(By.clazz("android.widget.EditText"))[index]
            field.click(); field.text = value
        }
        device.pressBack()
        device.waitForIdle(2000)
        repeat(3) {
            if (!device.hasObject(By.text("Sign in"))) device.findObject(By.scrollable(true))?.scroll(Direction.DOWN, .7f)
        }
        check(device.wait(Until.findObject(By.text("Sign in")), 5000) != null)
        device.findObject(By.text("Sign in")).click()
        home()
    }
    private fun home() { check(device.wait(Until.hasObject(By.text("Recently Added Albums")), 20000)) }
    @After fun cleanUp() { device.pressHome(); device.executeShellCommand("am force-stop $pkg"); server.close() }

    @Test fun coldStartupAndScroll() {
        val compilation = if (args.getString("baseline") == "true")
            CompilationMode.Partial(baselineProfileMode = BaselineProfileMode.Require, warmupIterations = 0)
            else CompilationMode.None()
        benchmark.measureRepeated(pkg, listOf(StartupTimingMetric(), FrameTimingMetric()),
            compilationMode = compilation, startupMode = StartupMode.COLD, iterations = 5,
            setupBlock = { pressHome() }) {
            startActivityAndWait()
            home()
            repeat(8) { device.swipe(540, if (it % 2 == 0) 1700 else 700, 540, if (it % 2 == 0) 700 else 1700, 20); device.waitForIdle(2000) }
        }
    }
}

class PlatformProfile {
    @get:Rule val profile = BaselineProfileRule()
    @Test fun generate() {
        val pkg = InstrumentationRegistry.getArguments().getString("targetPackage") ?: "io.github.segno_app.android.fx3"
        // PlatformBenchmark initializes synthetic credentials; this fixture independently logs in once.
        val fixture = PlatformBenchmark()
        fixture.setUp()
        try {
            profile.collect(pkg, maxIterations = 3, stableIterations = 2) {
                pressHome(); startActivityAndWait()
                val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                check(device.wait(Until.hasObject(By.text("Recently Added Albums")), 20000))
                repeat(4) { device.swipe(540, if (it % 2 == 0) 1700 else 700, 540, if (it % 2 == 0) 700 else 1700, 20); device.waitForIdle(2000) }
            }
        } finally { fixture.cleanUp() }
    }
}
