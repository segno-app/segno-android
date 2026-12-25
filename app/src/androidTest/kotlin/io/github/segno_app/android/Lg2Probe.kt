package io.github.segno_app.android

import android.app.Activity
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One frame of the sign-in page while the keyboard moves (px, window coordinates). */
internal data class Lg2Frame(
    val atMs: Long, val ime: Int, val imeAnimating: Boolean, val signIn: Rect?, val logo: Rect?, val word: Rect?,
    val focused: String?,
)

/**
 * LG-2 device probe. It installs a [WindowInsetsAnimation.Callback] on the decor view (dispatch continues to Compose
 * below it), which shows that the system's IME animation reaches the window under `adjustResize` + edge-to-edge, and
 * records one [Lg2Frame] per Choreographer frame from the Compose semantics tree (bounds include graphicsLayer
 * transforms, so they are what the user sees).
 */
internal class Lg2Probe(private val activity: Activity) {
    /** Interpolated IME bottoms reported by onProgress (px). */
    val progressEvents = CopyOnWriteArrayList<Int>()
    @Volatile var animating = false; private set
    @Volatile var ime = 0; private set
    /** uptime of the last IME animation end (the keyboard settled). */
    @Volatile var lastEndMs = 0L; private set
    val frames = CopyOnWriteArrayList<Lg2Frame>()
    @Volatile private var recording = false
    private val t0 = SystemClock.uptimeMillis()
    val density: Float get() = activity.resources.displayMetrics.density

    fun install() = onMain {
        activity.window.decorView.setWindowInsetsAnimationCallback(object :
            WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onPrepare(animation: WindowInsetsAnimation) {
                if (animation.typeMask and WindowInsets.Type.ime() != 0) animating = true
            }
            override fun onProgress(insets: WindowInsets, running: MutableList<WindowInsetsAnimation>): WindowInsets {
                if (running.any { it.typeMask and WindowInsets.Type.ime() != 0 }) {
                    ime = insets.getInsets(WindowInsets.Type.ime()).bottom
                    progressEvents += ime
                }
                return insets
            }
            override fun onEnd(animation: WindowInsetsAnimation) {
                if (animation.typeMask and WindowInsets.Type.ime() != 0) {
                    lastEndMs = SystemClock.uptimeMillis()
                    animating = false
                    ime = activity.window.decorView.rootWindowInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0
                }
            }
        })
    }

    fun uninstall() = onMain { activity.window.decorView.setWindowInsetsAnimationCallback(null) }

    /** Final (target) IME height and status-bar height, from the window's insets. */
    fun imeTarget(): Int = read { activity.window.decorView.rootWindowInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0 }
    fun imeVisible(): Boolean = read { activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }
    fun topInset(): Int = read { activity.window.decorView.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars())?.top ?: 0 }
    fun windowHeight(): Int = read { activity.window.decorView.height }

    fun snapshot(): Lg2Frame = read { frameNow() }

    /** Records a frame on every Choreographer frame until [stop]. */
    fun start() {
        frames.clear(); recording = true
        onMain {
            val cb = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (!recording) return
                    frames += frameNow()
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
            Choreographer.getInstance().postFrameCallback(cb)
        }
    }
    fun stop(): List<Lg2Frame> { recording = false; SystemClock.sleep(50); return frames.toList() }

    /** Waits until the keyboard animation is over and the page has had a few frames to settle. */
    fun awaitSettled(timeoutMs: Long = 10_000) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (!animating) { SystemClock.sleep(400); if (!animating) return }
            SystemClock.sleep(50)
        }
        error("the keyboard animation did not end within $timeoutMs ms")
    }

    private fun frameNow(): Lg2Frame {
        val nodes = semanticsNodes()
        // boundsInRoot includes the ancestors' graphicsLayer transforms (positionInRoot / localBoundingBoxOf from the semantics
        // node's layout coordinates did not, on device), so it is what the user sees.
        fun bounds(tag: String) = nodes.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }?.boundsInRoot
        val focused = nodes.firstOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true }
            ?.config?.getOrNull(SemanticsProperties.TestTag)
        return Lg2Frame(SystemClock.uptimeMillis() - t0, ime, animating, bounds("signIn"), bounds("loginLogo"), bounds("loginWordmark"), focused)
    }

    private fun semanticsNodes(): List<SemanticsNode> {
        val root = findRoot(activity.window.decorView) ?: return emptyList()
        val out = ArrayList<SemanticsNode>()
        fun walk(n: SemanticsNode) { out += n; n.children.forEach(::walk) }
        walk(root.semanticsOwner.unmergedRootSemanticsNode)
        return out
    }

    private fun findRoot(v: View): RootForTest? {
        if (v is RootForTest) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findRoot(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    private fun <T> read(block: () -> T): T {
        var value: T? = null
        onMain { value = block() }
        @Suppress("UNCHECKED_CAST") return value as T
    }
}

/**
 * Gboard on a test emulator may show its "Try out your stylus" onboarding sheet instead of the keyboard (Text/URI
 * fields). This dismisses it with its own Cancel button through the accessibility tree: Gboard app state only, no
 * system setting. Test roles only (the runner names the role); never on primary, the owner's device.
 */
internal object Lg2Gboard {
    private const val SHEET = "Try out your stylus"
    /** How often this process put Gboard back to its keyboard (reported in failures and the log). */
    @Volatile var restoredCount = 0

    /** What [turnOffStylusWriting] saw on Gboard's "Write in text fields" page (for the report and failures). */
    @Volatile var stylusPage = ""

    /**
     * Gboard's own preference, not a system setting: Settings → Write in text fields → its switch off, so Gboard shows its
     * normal keyboard for text fields again. Reached from the floating stylus toolbar. Test roles only (the same device
     * refusal as the settings gate: never primary, never the protected serial). It is never turned back on: the test
     * emulator keeps Gboard's "Write in text fields" off afterwards.
     */
    fun turnOffStylusWriting(): Boolean {
        if (testDeviceRefusal() != null) return false
        val role = InstrumentationRegistry.getArguments().getString("segnoTargetRole")
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        fun ime() = automation.windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.root
        fun walkFind(n: android.view.accessibility.AccessibilityNodeInfo?, d: Int, match: (android.view.accessibility.AccessibilityNodeInfo) -> Boolean): android.view.accessibility.AccessibilityNodeInfo? {
            if (n == null || d > 25) return null
            if (match(n)) return n
            for (i in 0 until n.childCount) walkFind(n.getChild(i), d + 1, match)?.let { return it }
            return null
        }
        fun clickIn(root: android.view.accessibility.AccessibilityNodeInfo?, text: String): Boolean {
            var node = walkFind(root, 0) { it.text?.toString() == text || it.contentDescription?.toString() == text } ?: return false
            while (!node.isClickable) node = node.parent ?: return false
            return node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
        }
        fun texts(): String {
            val out = mutableListOf<String>()
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, d: Int) {
                if (n == null || d > 25 || out.size > 40) return
                (n.text ?: n.contentDescription)?.let { out += it.toString().take(50) + if (n.isCheckable) "[${n.isChecked}]" else "" }
                for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
            }
            walk(automation.rootInActiveWindow, 0)
            return out.toString()
        }
        // BACK only closes what this opened: Gboard's settings screens, checked in front each time.
        fun gboardInFront() = automation.rootInActiveWindow?.packageName?.toString() == "com.google.android.inputmethod.latin"
        fun backFromGboard() {
            if (!gboardInFront()) return
            automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            android.os.SystemClock.sleep(1_000)
        }
        if (!clickIn(ime(), "More stylus options")) return false
        android.os.SystemClock.sleep(800)
        if (!clickIn(ime(), "Settings")) return false
        android.os.SystemClock.sleep(2_500)
        if (!gboardInFront()) return false // nothing opened: nothing to go back from
        var changed = false
        if (clickIn(automation.rootInActiveWindow, "Write in text fields")) {
            android.os.SystemClock.sleep(1_500)
            stylusPage = texts()
            val on = walkFind(automation.rootInActiveWindow, 0) { it.isCheckable && it.isChecked }
            if (on != null) {
                var node: android.view.accessibility.AccessibilityNodeInfo = on
                while (!node.isClickable) node = node.parent ?: break
                changed = node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                android.os.SystemClock.sleep(800)
                stylusPage += " -> " + texts()
            }
            backFromGboard() // the "Write in text fields" page
        }
        backFromGboard() // Gboard's settings
        if (changed) android.util.Log.i("SegnoLg2", "LG-2: turned off Gboard's \"Write in text fields\" ($role): $stylusPage")
        return changed
    }

    /** Window types and the IME window's texts, for a failure message. */
    fun describe(): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        return automation.windows.joinToString("; ") { w ->
            val texts = mutableListOf<String>()
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
                if (n == null || depth > 12 || texts.size > 30) return
                (n.text ?: n.contentDescription)?.let { texts += it.toString().take(30) }
                for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
            }
            if (w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) walk(w.root, 0)
            "type=${w.type} title=${w.title} $texts"
        }
    }

    fun dismissStylusOnboarding(): Boolean {
        if (testDeviceRefusal() != null) return false // test roles only, never primary or the protected serial
        val role = InstrumentationRegistry.getArguments().getString("segnoTargetRole")
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        fun ime() = automation.windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.root
        fun find(text: String): android.view.accessibility.AccessibilityNodeInfo? {
            fun walk(n: android.view.accessibility.AccessibilityNodeInfo?, depth: Int): android.view.accessibility.AccessibilityNodeInfo? {
                if (n == null || depth > 20) return null
                if (n.text?.toString() == text || n.contentDescription?.toString() == text) return n
                for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)?.let { return it }
                return null
            }
            return walk(ime(), 0)
        }
        fun click(text: String): Boolean {
            var node = find(text) ?: return false
            while (!node.isClickable) node = node.parent ?: return false
            return node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
        }
        val done = when {
            find(SHEET) != null -> click("Cancel")
            find("More stylus options") != null ->
                click("More stylus options") && run { android.os.SystemClock.sleep(800); click("Show on-screen keyboard") }
            else -> false
        }
        if (done) restoredCount++
        if (done) android.util.Log.i("SegnoLg2", "LG-2: Gboard back to its on-screen keyboard ($role)")
        return done
    }
}

/** Evidence under /sdcard/qa-tmp-lg2 (pulled to build/qa/lg-2 by the runner; synthetic data only). */
internal object Lg2Evidence {
    private var cleared = false
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    fun shell(command: String): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    private fun dir() {
        if (!cleared) { shell("rm -rf /sdcard/qa-tmp-lg2"); cleared = true }
        shell("mkdir -p /sdcard/qa-tmp-lg2")
    }
    fun shot(name: String) {
        dir()
        shell("screencap -p /sdcard/qa-tmp-lg2/$name")
    }
    /** Records the screen while [block] runs (at most 20 s). */
    fun record(name: String, block: () -> Unit) {
        dir()
        val pfd = automation.executeShellCommand("screenrecord --time-limit 20 /sdcard/qa-tmp-lg2/$name")
        SystemClock.sleep(1_000)
        try { block() } finally {
            SystemClock.sleep(500)
            shell("pkill -INT screenrecord")
            val done = CountDownLatch(1)
            Thread { runCatching { ParcelFileDescriptor.AutoCloseInputStream(pfd).readBytes() }; done.countDown() }.start()
            done.await(5, TimeUnit.SECONDS)
        }
    }
}
