package app.kultr.android.ui.player

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kultr.android.KultrApp
import app.kultr.android.ui.components.Pill
import app.kultr.android.ui.theme.Kultr
import app.kultr.core.api.ServerAddress
import app.kultr.core.connect.CodeKind
import app.kultr.core.connect.ConnectCrypto
import app.kultr.core.connect.DevicesState
import app.kultr.core.connect.LoginState
import app.kultr.core.connect.PassedLogin
import app.kultr.core.util.t
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.journeyapps.barcodescanner.camera.CenterCropStrategy

/* Konnekt's codes: showing one, typing one in, and reading one with the camera. */

/** The number to compare, or a code to type in. */
@Composable
internal fun Big(text: String) {
    SelectionContainer {
        Text(
            text,
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            color = Kultr.colors.ink,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        )
    }
}

/** A code works while it is on the screen: [hide] is called when it goes, but not for turning the phone. */
@Composable
internal fun WhileShown(hide: () -> Unit) {
    val activity = LocalActivity.current
    val latest by rememberUpdatedState(hide)
    DisposableEffect(Unit) { onDispose { if (activity?.isChangingConfigurations != true) latest() } }
}

@Composable
internal fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

/** For somebody else's device: to scan, or to type in. */
@Composable
internal fun VisitCode(code: String) {
    val center = KultrApp.graph.devices.center
    WhileShown(center::hideVisitCode)
    // The other person needs a moment, and a phone that goes to sleep takes the code with it.
    KeepScreenOn()
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Body(t("On the other device, scan this, or open Konnekt in Kultr, choose “Enter a code” and type it. It works once, for ten minutes, while this stays open."))
        Qr(ConnectCrypto.addressOfCode(code), Modifier.align(Alignment.CenterHorizontally).widthIn(max = 240.dp))
        Big(ConnectCrypto.showCode(code))
        Pill(t("Done"), onClick = center::hideVisitCode)
    }
}

/** Dark on white in every theme: not every camera reads it the other way round. */
@Composable
internal fun Qr(text: String, modifier: Modifier) {
    val label = t("QR code")
    val modules = remember(text) {
        QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 3))
    }
    Canvas(
        modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(Kultr.radii.md))
            .background(Color.White)
            .semantics { contentDescription = label },
    ) {
        val side = size.width / modules.width
        for (y in 0 until modules.height) {
            for (x in 0 until modules.width) {
                // A hair over its edge, so no light shows between two of them.
                if (modules[x, y]) drawRect(Color(0xFF1C1A17), Offset(x * side, y * side), Size(side + 0.5f, side + 0.5f))
            }
        }
    }
}

/** What both devices agree to with a visitor's code. */
private fun agreement(): String =
    t("Both devices can then play their music on the other one and control what plays there, until one of you disconnects. For the music itself the two may connect directly, and then see each other’s internet address.")

/** For every kind of code: how long it is says which one it is. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CodeEntry(state: DevicesState, typed: String, onScan: () -> Unit, onDone: (connected: Boolean) -> Unit) {
    val graph = KultrApp.graph
    val logins = graph.devices.center.logins
    val profile by graph.auth.active.collectAsStateWithLifecycle()
    val signingIn by logins.state.collectAsStateWithLifecycle()
    val signedIn = profile != null
    val code = ConnectCrypto.readCode(typed)
    val login = remember(profile, code?.kind) { if (code?.kind == CodeKind.LOGIN) graph.auth.ownLogin() else null }
    val knocking = state.knocking || signingIn.looking
    val possible = !knocking && when (code?.kind) {
        CodeKind.VISIT -> true
        CodeKind.LINK -> signedIn
        CodeKind.LOGIN -> login != null
        null -> false
    }
    Arrived(state, onDone)
    // Closed, the new device hears a no, unless the login is on its way.
    WhileShown(logins::leave)
    // Once the new device has answered, or hasn't for a while, there is nothing more to do here.
    var gave by remember { mutableStateOf(false) }
    LaunchedEffect(signingIn.giving) { if (signingIn.giving) gave = true else if (gave) onDone(false) }
    val new = signingIn.found
    if (new != null && login != null) {
        PassLogin(new, login, giving = signingIn.giving) { onDone(false) }
        return
    }
    fun connect() {
        if (!possible || code == null) return
        graph.devices.center.enter(code)
        if (code.kind == CodeKind.LINK) onDone(false)
    }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Body(t("Type the code the other device shows."))
        OutlinedTextField(
            value = typed,
            onValueChange = { graph.devices.typedCode.value = it.uppercase() },
            enabled = !knocking,
            placeholder = { Text("XXXX-XXXX", fontFamily = FontFamily.Monospace) },
            singleLine = true,
            textStyle = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { connect() }),
            modifier = Modifier.fillMaxWidth(),
        )
        when {
            code?.kind == CodeKind.LINK && !signedIn -> Small(t("This code links your own devices. Sign in to a server or choose a music folder first."))
            code?.kind == CodeKind.VISIT -> Small(agreement())
            code?.kind == CodeKind.LOGIN && login != null -> Small(t("This code signs a new device in with your login. You are asked before it gets it."))
            code?.kind == CodeKind.LOGIN -> Small(t("This code signs a new device in. This Kultr isn’t signed in to a server itself, so it has no login to pass on."))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill(t("Cancel"), onClick = { onDone(false) })
            if (hasCamera() && !knocking) Pill(t("Scan"), icon = Icons.Rounded.QrCodeScanner, onClick = onScan)
            Pill(
                when {
                    knocking -> t("Connecting…")
                    code?.kind == CodeKind.LINK -> t("Link")
                    code?.kind == CodeKind.LOGIN -> t("Continue")
                    else -> t("Connect")
                },
                accent = true,
                enabled = possible,
                onClick = ::connect,
            )
        }
    }
}

/** "Sign in “Phone”?": the login only leaves this device after a yes. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PassLogin(device: LoginState.NewDevice, login: PassedLogin, giving: Boolean, onDone: () -> Unit) {
    val server = ServerAddress.spoken(login.url)
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(t("Sign in “%@”?", device.name), style = MaterialTheme.typography.titleMedium, color = Kultr.colors.ink)
        Body(t("It gets your login for %@ and stays signed in. Say yes only if it is your own device and you have it in front of you.", server))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill(t("No"), enabled = !giving, onClick = onDone)
            Pill(
                if (giving) t("Signing in…") else t("Yes, sign it in"),
                icon = Icons.Rounded.Check,
                accent = true,
                enabled = !giving,
                onClick = { KultrApp.graph.devices.center.logins.give(login, server) },
            )
        }
    }
}

/** Says when another shared device came, while this is on the screen. */
@Composable
private fun Arrived(state: DevicesState, onDone: (Boolean) -> Unit) {
    val before = remember { state.visits.map { it.id }.toSet() }
    val done by rememberUpdatedState(onDone)
    LaunchedEffect(state.visits) { if (state.visits.any { it.id !in before }) done(true) }
}

// ----------------------------------------------------------------- camera --

@Composable
internal fun hasCamera(): Boolean {
    val context = LocalContext.current
    return remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
}

private fun mayUseCamera(context: Context) =
    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

/** The camera, until it sees one of Konnekt's codes. Android asks for it the first time. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ScanCode(onType: () -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val devices = KultrApp.graph.devices
    var allowed by remember { mutableStateOf(mayUseCamera(context)) }
    var refused by remember { mutableStateOf(false) }
    val asking = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        allowed = it
        refused = !it
    }
    LaunchedEffect(Unit) { if (!allowed) asking.launch(Manifest.permission.CAMERA) }
    // Allowed in Android's settings in the meantime.
    LifecycleResumeEffect(Unit) {
        allowed = mayUseCamera(context)
        onPauseOrDispose { }
    }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        when {
            allowed -> {
                Body(t("Point the camera at the QR code the other device shows."))
                Camera { text ->
                    val code = ConnectCrypto.readCode(text) ?: return@Camera false
                    devices.typedCode.value = ConnectCrypto.showCode(code.code)
                    // Whoever scans a code here means it; one of the person's own is confirmed first, and a new device before it gets a login.
                    if (code.kind != CodeKind.LINK) devices.center.enter(code)
                    onType()
                    true
                }
                Small(agreement())
            }
            refused -> Body(t("Kultr may not use the camera. Allow it in Android’s settings, or type the code in."))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill(t("Cancel"), onClick = onCancel)
            if (refused && !allowed) {
                Pill(t("Open settings"), onClick = {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                })
            }
            Pill(t("Type it instead"), icon = Icons.Rounded.Keyboard, onClick = onType)
        }
    }
}

/** Gives [onText] what it reads until that says it was the right one. */
@Composable
private fun ColumnScope.Camera(onText: (String) -> Boolean) {
    val latest by rememberUpdatedState(onText)
    val context = LocalContext.current
    val view = remember {
        var found = false
        BarcodeView(context).apply {
            // Drawn like everything else, so it moves with the sheet and has its round corners.
            isUseTextureView = true
            previewScalingStrategy = CenterCropStrategy()
            marginFraction = 0.0
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            decodeContinuous { result ->
                if (!found && latest(result.text)) {
                    found = true
                    stopDecoding()
                }
            }
        }
    }
    LifecycleResumeEffect(view) {
        view.resume()
        onPauseOrDispose { view.pause() }
    }
    Box(
        Modifier
            .align(Alignment.CenterHorizontally)
            .widthIn(max = 320.dp)
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(Kultr.radii.lg))
            .background(Color.Black),
    ) { AndroidView(factory = { view }, modifier = Modifier.matchParentSize()) }
}
