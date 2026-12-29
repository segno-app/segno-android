package io.github.segno_app.android.ui.login

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.github.segno_app.android.session.*
import io.github.segno_app.android.ui.theme.LoginAccent
import kotlinx.coroutines.launch

/**
 * Session gate for the library shell. An expired session (NeedsLogin) keeps the shell, with its snapshots,
 * navigation and mini player, and adds the re-login sheet and a sign-in banner (spec 2.1 / 12.2). Restoring (LG-5) is
 * the plain background.
 */
@Composable
fun SessionRoot(repository: SessionRepository,
    /** MS-1: open Music storage once the shell shows; dropped when nobody is signed in. [musicStorageOpened] clears it. */
    openMusicStorage: Boolean = false, musicStorageOpened: () -> Unit = {}) {
    val state by repository.state.collectAsState()
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        val current = state
        val shellSession = when (current) {
            is SessionState.Connected -> current.session
            is SessionState.NeedsLogin -> current.session
            else -> null
        }
        // One call site for both states, so the shell and its screen models survive Connected <-> NeedsLogin.
        var dismissed by remember(shellSession?.token) { mutableStateOf(false) }
        // MS-1: without an account the app opens normally (the login page), and a later sign-in doesn't jump to storage.
        if (openMusicStorage && shellSession == null && current !is SessionState.Restoring) LaunchedEffect(Unit) { musicStorageOpened() }
        if (shellSession != null) io.github.segno_app.android.ui.LibraryShell(shellSession, openMusicStorage, musicStorageOpened) {
            if (current is SessionState.NeedsLogin) io.github.segno_app.android.ui.theme.LoginTheme { Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().testTag("signInBanner")) {
                Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.error, androidx.compose.foundation.shape.CircleShape)
                        .testTag("needsLoginDot").semantics { contentDescription = "Needs login" })
                    Spacer(Modifier.width(8.dp))
                    Text("Signed out · Sign in", Modifier.weight(1f))
                    TextButton(onClick = { dismissed = false }) { Text("Sign in") }
                }
            } }
        }
        // Sign-in surfaces always use the fixed login cyan (LG-1, DS-2).
        if (current is SessionState.NeedsLogin) io.github.segno_app.android.ui.theme.LoginTheme { ReloginSheet(repository, current.session, dismissed) { dismissed = it } }
        else if (current is SessionState.IncompatibleVersion) io.github.segno_app.android.ui.theme.LoginTheme { IncompatibleVersionScreen(repository, current.session, current.message) }
        // LG-5: while the saved sign-in is read (cold start) only the background shows, so no login page flashes before Home.
        else if (shellSession == null && current !is SessionState.Restoring) io.github.segno_app.android.ui.theme.LoginTheme { LoginScreen(repository) }
    }
}

@Composable
private fun IncompatibleVersionScreen(repository: SessionRepository, session: Session, message: String) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().padding(horizontal = 28.dp).testTag("incompatibleVersionScreen"),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Can't connect to ${hostOf(session.serverUrl)}", style = MaterialTheme.typography.headlineSmall, color = Text1)
        Spacer(Modifier.height(12.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium, color = Text2, modifier = Modifier.testTag("incompatibleVersionMessage"))
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = {
                if (busy) return@Button
                busy = true
                scope.launch { try { repository.reverify() } finally { busy = false } }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("incompatibleVersionRetry"),
        ) { Text("Try again") }
        Spacer(Modifier.height(8.dp))
        TextButton(
            onClick = {
                if (busy) return@TextButton
                busy = true
                scope.launch { try { repository.signOut() } finally { busy = false } }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().testTag("incompatibleVersionSignOut"),
        ) { Text("Sign out") }
    }
}

/**
 * The re-login sheet (spec 12.2, LG-1): only the password is asked for; server and user stay fixed, and "Change" signs
 * out after a confirmation. Laid out in flow, so longer text or a larger font pushes the fields down instead of
 * overlapping; the header tint is always the login cyan.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReloginSheet(repository: SessionRepository, session: Session, dismissed: Boolean, setDismissed: (Boolean) -> Unit) {
    var password by remember(session.token, dismissed) { mutableStateOf("") }
    var visible by remember(session.token, dismissed) { mutableStateOf(false) }
    var error by remember(session.token, dismissed) { mutableStateOf<LoginError?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // The sign-out outlives the sheet (its logout call may take a while).
    val appScope = (androidx.compose.ui.platform.LocalContext.current.applicationContext as? io.github.segno_app.android.SegnoApp)?.scope ?: scope
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val autofill = LocalAutofillManager.current
    val host = hostOf(session.serverUrl)
    // Whoever is on the way of an http address can ask for the password again, so this sheet always shows LG-3's notice
    // and a second press, however often the user agreed before, and again each time it opens.
    val plainHttp = PlainHttpConsent.isPlainHttp(session.serverUrl)
    var noticeAt by remember(session.token, dismissed) { mutableStateOf<Long?>(null) }
    HideFromRecents(visible && !dismissed)
    fun submit() {
        if (busy) return
        if (plainHttp) {
            val now = android.os.SystemClock.uptimeMillis()
            val shown = noticeAt
            if (shown == null) { noticeAt = now; return }
            if (now - shown < NoticeGuardMillis) return
        }
        busy = true
        error = null
        scope.launch {
            try { error = repository.login(session.serverUrl, session.username, password) { autofill?.commit() } }
            finally { busy = false }
        }
    }
    if (!dismissed) ModalBottomSheet(onDismissRequest = { setDismissed(true) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), containerColor = Color(0xFF131518),
        scrimColor = Color.Black.copy(alpha = .56f), // spec §4 sheets
        dragHandle = { Box(Modifier.padding(top = 10.dp).size(32.dp, 4.dp).background(Color.White.copy(alpha = .3f), RoundedCornerShape(2.dp))) },
        modifier = Modifier.testTag("reloginSheet")) {
        // One frame first, so the field's focus listeners (ring, label colour) are collecting when focus arrives.
        LaunchedEffect(dismissed) { withFrameNanos { }; focus.requestFocus(); keyboard?.show() }
        Column(Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(0f to LoginAccent.surface, 1f to Color(0xFF131518), endY = with(LocalDensity.current) { 220.dp.toPx() }))
            .imePadding().verticalScroll(rememberScrollState()).padding(top = 10.dp, bottom = 28.dp)) {
            Text("SIGN IN AGAIN", Modifier.padding(horizontal = 20.dp).testTag("reloginKicker"), style = kickerStyle(), color = LoginAccent.text)
            Text("The server needs your password again", Modifier.padding(start = 20.dp, end = 20.dp, top = 6.dp).testTag("reloginTitle"),
                style = MaterialTheme.typography.headlineSmall.copy(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.01).em), color = Text1)
            Text(buildAnnotatedString {
                append("The sign-in for ")
                withStyle(SpanStyle(color = Text1, fontWeight = FontWeight.SemiBold)) { append(session.username) }
                append(" on ")
                withStyle(SpanStyle(color = Text1, fontWeight = FontWeight.SemiBold)) { append(host) }
                append(" no longer works. Maybe the password was changed on the server.")
            }, Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp).testTag("reloginBody"),
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp), color = Text2)
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) {
                LoginField("${session.username} · $host", {}, "Signed in as", Icons.Default.Person, readOnly = true,
                    trailing = {
                        TextButton(onClick = { confirm = true }, enabled = !busy, modifier = Modifier.padding(end = 4.dp),
                            colors = ButtonDefaults.textButtonColors(contentColor = LoginAccent.text)) {
                            Text("Change", style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight(650)))
                        }
                    }, modifier = Modifier.testTag("reloginAccount"))
                Spacer(Modifier.height(12.dp))
                LoginField(password, { password = it; error = null }, "Password", Icons.Default.Lock, enabled = !busy,
                    error = error?.message,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailing = { VisibilityToggle(visible, !busy) { visible = !visible } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.testTag("reloginPasswordBlock"),
                    fieldModifier = Modifier.focusRequester(focus).testTag("reloginPassword")
                        .semantics { contentType = ContentType.Password })
                if (noticeAt != null) HttpNotice(host, Modifier.padding(top = 12.dp))
                Spacer(Modifier.height(16.dp))
                SignInPill(busy, enabled = !busy, onClick = { submit() }, modifier = Modifier.testTag("reloginSignIn"), anyway = noticeAt != null)
                Spacer(Modifier.height(4.dp))
                TextButton(onClick = { setDismissed(true) }, colors = ButtonDefaults.textButtonColors(contentColor = Text2),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("reloginNotNow")) {
                    Text("Not now · keep browsing", style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold))
                }
            }
        }
    }
    if (confirm) io.github.segno_app.android.ui.common.SignOutDialog(onDismiss = { confirm = false }, onSignOut = { confirm = false; appScope.launch { repository.signOut() } })
}
