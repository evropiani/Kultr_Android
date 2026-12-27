package app.kultr.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kultr.android.AppGraph
import app.kultr.android.data.AuthRepository
import app.kultr.android.ui.KMark
import app.kultr.android.ui.components.ArtworkBackdropPlain
import app.kultr.android.ui.player.Big
import app.kultr.android.ui.player.KeepScreenOn
import app.kultr.android.ui.player.Qr
import app.kultr.android.ui.player.WhileShown
import app.kultr.android.ui.theme.Kultr
import app.kultr.android.ui.theme.LocalReduceMotion
import app.kultr.core.api.AuthMode
import app.kultr.core.api.FoundServer
import app.kultr.core.api.ServerAddress
import app.kultr.core.api.describeError
import app.kultr.core.api.normalizeServerUrl
import app.kultr.core.connect.ConnectCrypto
import app.kultr.core.connect.LoginState
import app.kultr.core.util.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class Step { SERVER, USER, PASSWORD, CODE }

private val FoundServerSaver = listSaver<FoundServer?, String?>(
    save = { found -> found?.let { listOf(it.url, it.type, it.version) }.orEmpty() },
    restore = { saved -> saved.takeIf { it.size == 3 }?.let { FoundServer(it[0].orEmpty(), it[1], it[2]) } },
)

/**
 * Signing in: one card that grows. It asks for one thing at a time, and what
 * is settled stays above as a line that can be changed. The server is asked
 * for a sign of life before anybody types a password. Also used to add a
 * second server, or to sign back in to a saved one.
 */
@Composable
fun LoginScreen(
    graph: AppGraph,
    title: String = t("Sign in to Kultr"),
    prefillUrl: String = "",
    prefillUser: String = "",
    prefillLabel: String = "",
    cancelTitle: String = t("Cancel"),
    onCancel: (() -> Unit)? = null,
    onDone: () -> Unit = {},
) {
    val colors = Kultr.colors
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    // Signing back in to a saved server only takes the password.
    val start = if (prefillUrl.isEmpty()) Step.SERVER else if (prefillUser.isEmpty()) Step.USER else Step.PASSWORD
    var step by rememberSaveable { mutableStateOf(start) }
    var url by rememberSaveable { mutableStateOf(prefillUrl) }
    var found by rememberSaveable(stateSaver = FoundServerSaver) {
        mutableStateOf(if (prefillUrl.isEmpty()) null else FoundServer(normalizeServerUrl(prefillUrl)))
    }
    var user by rememberSaveable { mutableStateOf(prefillUser) }
    var password by rememberSaveable { mutableStateOf("") }
    var label by rememberSaveable { mutableStateOf(prefillLabel) }
    var plain by rememberSaveable { mutableStateOf(false) }
    var showPassword by rememberSaveable { mutableStateOf(false) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Pair<Step, String>?>(null) }
    val fields = remember { mapOf(Step.SERVER to FocusRequester(), Step.USER to FocusRequester(), Step.PASSWORD to FocusRequester()) }

    // Signed in, with a password or with a code: this page is done, and Kultr says welcome.
    val greeting by graph.greeting.collectAsStateWithLifecycle()
    val done by rememberUpdatedState(onDone)
    LaunchedEffect(greeting != null) {
        if (greeting == null) return@LaunchedEffect
        focus.clearFocus()
        done()
    }
    // What a saved server is, for the line that names it.
    LaunchedEffect(Unit) {
        val known = found ?: return@LaunchedEffect
        if (known.type != null || known.version != null) return@LaunchedEffect
        runCatching { graph.auth.findServer(known.url) }.onSuccess { if (found?.url == it.url) found = it }
    }

    var moved by remember { mutableStateOf(false) }
    fun go(next: Step) {
        problem = null
        step = next
        moved = true
    }
    // Once the next field is open, as a closed one takes no focus. The one before
    // lets go of the keyboard only then, so it stays where it is.
    LaunchedEffect(step) {
        if (!moved) return@LaunchedEffect
        val field = fields[step]
        if (field == null) focus.clearFocus() else field.requestFocus()
    }

    fun submit() {
        if (busy) return
        problem = null
        when (step) {
            Step.SERVER -> if (url.isBlank()) {
                problem = Step.SERVER to t("Type your server’s address.")
            } else {
                busy = true
                scope.launch {
                    try {
                        found = graph.auth.findServer(url)
                        // Unless a code was asked for meanwhile.
                        if (step == Step.SERVER) go(Step.USER)
                    } catch (err: CancellationException) {
                        throw err
                    } catch (err: Exception) {
                        problem = Step.SERVER to describeError(err)
                    } finally {
                        busy = false
                    }
                }
            }
            Step.USER -> if (user.isBlank()) problem = Step.USER to t("Type your username.") else go(Step.PASSWORD)
            Step.PASSWORD -> {
                busy = true
                scope.launch {
                    val input = AuthRepository.LoginInput(found?.url ?: url, user, password, label, if (plain) AuthMode.PLAIN else AuthMode.TOKEN)
                    graph.signIn(input)?.let { problem = Step.PASSWORD to it }
                    busy = false
                }
            }
            Step.CODE -> Unit
        }
    }

    Box(Modifier.fillMaxSize()) {
        ArtworkBackdropPlain()
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            KMark(58.dp, Modifier.padding(top = 12.dp))
            Text(
                title,
                style = MaterialTheme.typography.headlineMedium,
                color = colors.ink,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 16.dp, bottom = 22.dp).semantics { heading() },
            )
            val shape = RoundedCornerShape(Kultr.radii.lg)
            Column(
                Modifier
                    .widthIn(max = 460.dp)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(colors.elevated)
                    .border(1.dp, colors.line, shape),
            ) {
                Settled(
                    shown = found != null && (step == Step.USER || step == Step.PASSWORD),
                    text = ServerAddress.spoken(found?.url.orEmpty()),
                    hint = found?.about.orEmpty(),
                ) { go(Step.SERVER) }
                Settled(shown = step == Step.PASSWORD, text = user.trim(), hint = t("Username")) { go(Step.USER) }

                Question(step == Step.SERVER, t("What’s your server’s address?")) {
                    Field(
                        url,
                        { url = it },
                        label = t("Server address"),
                        placeholder = "music.example.com",
                        focus = fields.getValue(Step.SERVER),
                        options = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                        onSubmit = ::submit,
                    )
                    Problem(problem, Step.SERVER)
                    Go(t("Continue"), if (busy) t("Looking for it…") else null, ::submit)
                    LinkButton(t("Signed in on another device? Use a code")) { go(Step.CODE) }
                }

                Question(step == Step.USER, t("Who’s listening?")) {
                    Field(
                        user,
                        { user = it },
                        label = t("Username"),
                        focus = fields.getValue(Step.USER),
                        content = ContentType.Username,
                        options = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                        onSubmit = ::submit,
                    )
                    Problem(problem, Step.USER)
                    Go(t("Continue"), null, ::submit)
                }

                Question(step == Step.PASSWORD, t("Your password")) {
                    Field(
                        password,
                        { password = it },
                        label = t("Password"),
                        focus = fields.getValue(Step.PASSWORD),
                        content = ContentType.Password,
                        options = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
                        hidden = !showPassword,
                        onSubmit = ::submit,
                    ) {
                        val words = if (showPassword) t("Hide password") else t("Show password")
                        Text(
                            if (showPassword) t("Hide") else t("Show"),
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(Kultr.radii.xs))
                                .clickable(role = Role.Button) { showPassword = !showPassword }
                                .semantics { contentDescription = words }
                                .padding(8.dp),
                        )
                    }
                    Problem(problem, Step.PASSWORD)
                    Go(t("Sign in"), if (busy) t("Signing in…") else null, ::submit)
                    Text(
                        t("Your password stays on this phone, sealed by the Android keystore, and is only ever sent to your own server."),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.ink3,
                    )
                    Advanced(advanced, { advanced = it }, label, { label = it }, plain) { plain = it }
                }

                Fold(step == Step.CODE) {
                    if (step == Step.CODE) SignInCode(graph) { go(Step.SERVER) }
                }
            }
            if (onCancel != null) {
                TextButton(onClick = onCancel, modifier = Modifier.padding(top = 12.dp)) { Text(cancelTitle, color = colors.ink2) }
            }
        }
    }
}

// ------------------------------------------------------------ the card's parts --

/**
 * Keeps what is in it while it is closed: a password manager fills in both
 * fields at once, and the keyboard can move on without going down.
 */
@Composable
private fun Fold(open: Boolean, content: @Composable () -> Unit) {
    val part by animateFloatAsState(if (open) 1f else 0f, if (LocalReduceMotion.current) snap() else tween(320), label = "fold")
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier
            .fillMaxWidth()
            .clipToBounds()
            .alpha(part)
            .layout { measurable, constraints ->
                val whole = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                layout(whole.width, (whole.height * part).roundToInt()) { whole.place(0, 0) }
            }
            .onFocusChanged { focused = it.hasFocus }
            // A field keeps the keyboard until the next one has it.
            .focusProperties { canFocus = open || focused },
    ) { content() }
}

@Composable
private fun Question(open: Boolean, title: String, content: @Composable ColumnScope.() -> Unit) {
    Fold(open) {
        Column(
            Modifier.fillMaxWidth().then(if (LocalReduceMotion.current) Modifier else Modifier.animateContentSize()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge, color = Kultr.colors.ink, modifier = Modifier.semantics { heading() })
            content()
        }
    }
}

/** A finished step: what it was answered with, and a tap to change it. */
@Composable
private fun Settled(shown: Boolean, text: String, hint: String, onChange: () -> Unit) {
    val colors = Kultr.colors
    Fold(shown) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = shown, onClickLabel = t("Change"), onClick = onChange)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Rounded.Check, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
                Column(Modifier.weight(1f)) {
                    Text(text, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = colors.ink, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    if (hint.isNotEmpty()) Text(hint, style = MaterialTheme.typography.bodySmall, color = colors.ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(t("Change"), style = MaterialTheme.typography.labelLarge, color = colors.accent)
            }
            HorizontalDivider(color = colors.line)
        }
    }
}

@Composable
private fun Field(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    placeholder: String = label,
    focus: FocusRequester = remember { FocusRequester() },
    content: ContentType? = null,
    options: KeyboardOptions = KeyboardOptions.Default,
    hidden: Boolean = false,
    onSubmit: () -> Unit = {},
    trailing: @Composable () -> Unit = {},
) {
    val colors = Kultr.colors
    val style = MaterialTheme.typography.bodyLarge.copy(color = colors.ink)
    BasicTextField(
        value,
        onChange,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(colors.accent),
        visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = options,
        keyboardActions = KeyboardActions { onSubmit() },
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focus)
            .semantics {
                contentDescription = label
                if (content != null) contentType = content
            },
    ) { inner ->
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clip(RoundedCornerShape(Kultr.radii.sm))
                .background(colors.sand)
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f).padding(vertical = 14.dp)) {
                if (value.isEmpty()) Text(placeholder, style = style, color = colors.ink3, maxLines = 1)
                inner()
            }
            trailing()
        }
    }
}

@Composable
private fun Problem(problem: Pair<Step, String>?, at: Step) = Wrong(problem?.takeIf { it.first == at }?.second)

@Composable
private fun Wrong(text: String?) {
    if (text == null) return
    Text(text, style = MaterialTheme.typography.bodyMedium, color = Kultr.colors.danger, modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
}

/** The one button that leads on; while it works it says at what ([doing]). */
@Composable
private fun Go(title: String, doing: String?, onClick: () -> Unit) {
    val colors = Kultr.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(Kultr.radii.sm))
            .background(colors.accent)
            .clickable(enabled = doing == null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
    ) {
        if (doing != null) CircularProgressIndicator(color = colors.onAccent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
        Text(doing ?: title, style = MaterialTheme.typography.titleMedium, color = colors.onAccent)
    }
}

@Composable
private fun LinkButton(title: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(title, color = Kultr.colors.accent, textAlign = TextAlign.Center)
    }
}

@Composable
private fun ColumnScope.Advanced(open: Boolean, onOpen: (Boolean) -> Unit, label: String, onLabel: (String) -> Unit, plain: Boolean, onPlain: (Boolean) -> Unit) {
    val colors = Kultr.colors
    val turn by animateFloatAsState(if (open) 180f else 0f, label = "chevron")
    val state = if (open) t("Open") else t("Closed")
    Row(
        Modifier
            .clip(RoundedCornerShape(Kultr.radii.xs))
            .clickable(role = Role.Button) { onOpen(!open) }
            .semantics { stateDescription = state }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(t("Advanced options"), style = MaterialTheme.typography.labelLarge, color = colors.ink2)
        Icon(Icons.Rounded.ExpandMore, contentDescription = null, tint = colors.ink2, modifier = Modifier.size(20.dp).rotate(turn))
    }
    AnimatedVisibility(open) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Field(label, onLabel, label = t("Name for this server, optional"), options = KeyboardOptions(imeAction = ImeAction.Done))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(t("Send the password in plain form"), style = MaterialTheme.typography.bodyLarge, color = colors.ink)
                    Text(
                        t("Only needed if your server has token authentication disabled. Use HTTPS if you turn this on."),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.ink3,
                    )
                }
                Switch(checked = plain, onCheckedChange = onPlain)
            }
        }
    }
}

/** The code another Kultr types in or scans to pass its login on. */
@Composable
private fun SignInCode(graph: AppGraph, onPassword: () -> Unit) {
    val colors = Kultr.colors
    val logins = graph.devices.center.logins
    val state by logins.state.collectAsStateWithLifecycle()
    fun new() = logins.show { login ->
        graph.signIn(AuthRepository.LoginInput(login.url, login.user, login.pass, login.name.orEmpty(), if (login.auth == "plain") AuthMode.PLAIN else AuthMode.TOKEN))
    }
    // Turning the phone keeps the one there is.
    LaunchedEffect(Unit) { if (logins.state.value.let { it.code == null && it.over == null }) new() }
    WhileShown(logins::hide)
    // A phone that goes to sleep takes the code with it.
    KeepScreenOn()

    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            t("Sign in with a code"),
            style = MaterialTheme.typography.titleLarge,
            color = colors.ink,
            modifier = Modifier.fillMaxWidth().semantics { heading() },
        )
        val wrong = state.failed ?: when (state.over) {
            LoginState.Over.REFUSED -> t("The other device said no.")
            LoginState.Over.OLD -> t("The code was only good for ten minutes.")
            null -> null
        }
        val waiting = state.server?.let { t("Signing in to %@…", it) } ?: state.from?.let { t("Now say yes on “%@”.", it) }
        when {
            wrong != null -> {
                Wrong(wrong)
                Go(t("New code"), null, ::new)
            }
            waiting != null -> Row(
                Modifier.padding(vertical = 26.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(color = colors.accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                Text(waiting, style = MaterialTheme.typography.bodyLarge, color = colors.ink)
            }
            else -> {
                val code = state.code
                if (code == null) {
                    Spacer(Modifier.height(200.dp))
                } else {
                    Qr(ConnectCrypto.addressOfLoginCode(code), Modifier.widthIn(max = 200.dp))
                    Big(ConnectCrypto.showCode(code))
                }
                Text(
                    t("In a Kultr that is signed in, open Konnekt, choose “Enter a code” and scan or type this."),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.ink2,
                    textAlign = TextAlign.Center,
                )
            }
        }
        LinkButton(t("Use a password instead"), onPassword)
    }
}
