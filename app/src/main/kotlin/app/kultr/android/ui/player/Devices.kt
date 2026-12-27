package app.kultr.android.ui.player

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Laptop
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PhoneIphone
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kultr.android.KultrApp
import app.kultr.android.data.MessageKind
import app.kultr.android.data.UiMessage
import app.kultr.android.ui.components.ConfirmDialog
import app.kultr.android.ui.components.Pill
import app.kultr.android.ui.components.SettingRow
import app.kultr.android.ui.theme.Kultr
import app.kultr.core.connect.ConnectCrypto
import app.kultr.core.connect.DevicePhase
import app.kultr.core.connect.DevicesState
import app.kultr.core.connect.JoinRequest
import app.kultr.core.connect.KnownDevice
import app.kultr.core.connect.LinkedDevice
import app.kultr.core.connect.VisitShown
import app.kultr.core.util.t
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/*
 * Konnekt: the button, the two lists of devices, letting new ones in, and the
 * settings. Its codes are in DeviceCodes.kt.
 */

private fun iconFor(os: String): ImageVector = when (os) {
    "ios" -> Icons.Rounded.PhoneIphone
    "android" -> Icons.Rounded.PhoneAndroid
    "desktop" -> Icons.Rounded.Laptop
    else -> Icons.Rounded.Public
}

@Composable
private fun rememberDevices(): DevicesState = KultrApp.graph.devices.state.collectAsStateWithLifecycle().value

/** The device this phone is the remote control for, by name; null when it plays itself. */
@Composable
fun controlledDevice(): String? {
    val devices = rememberDevices()
    return if (devices.controlling == null) null else devices.controlledName ?: t("The other device")
}

/** Opens the list of devices; lit while this phone controls one of them. */
@Composable
fun DevicesButton() {
    val controlled = controlledDevice()
    val colors = Kultr.colors
    IconButton(onClick = { KultrApp.graph.devices.sheetOpen.value = true }) {
        Icon(
            Icons.Rounded.Devices,
            contentDescription = if (controlled != null) t("Playing on %@", controlled) else t("Konnekt"),
            tint = if (controlled != null) colors.accent else colors.ink2,
        )
    }
}

// ------------------------------------------------------------------ sheet --

/** The lists of devices, and "Allow this device?" wherever Kultr is when a new one asks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesSheetHost() {
    val devices = KultrApp.graph.devices
    val state = rememberDevices()
    val open by devices.sheetOpen.collectAsStateWithLifecycle()
    val confirming = state.phase == DevicePhase.CONFIRMING
    if (!open && state.requests.isEmpty() && !confirming) return
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    fun closed() {
        devices.sheetOpen.value = false
        devices.typedCode.value = null
    }
    fun close() {
        scope.launch { sheet.hide() }.invokeOnCompletion { closed() }
    }
    ModalBottomSheet(
        onDismissRequest = {
            closed()
            devices.center.ignoreRequests()
            devices.center.confirmLink(false)
        },
        sheetState = sheet,
        containerColor = Kultr.colors.elevated,
    ) {
        Column(
            Modifier
                .animateContentSize()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            val request = state.requests.firstOrNull()
            when {
                request != null -> AllowDevice(request)
                confirming -> ConfirmLink(state.number.orEmpty())
                else -> DevicesPanel(state, onDone = ::close)
            }
        }
    }
}

@Composable
private fun DevicesPanel(state: DevicesState, onDone: () -> Unit) {
    val graph = KultrApp.graph
    val center = graph.devices.center
    val typed by graph.devices.typedCode.collectAsStateWithLifecycle()
    var scanning by rememberSaveable { mutableStateOf(false) }
    // Phones that went to sleep still look connected until they are asked.
    LaunchedEffect(Unit) { center.lookAround() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Title(t("Konnekt"), Modifier.weight(1f))
        TextButton(onClick = onDone) { Text(t("Done")) }
    }
    OnOff(state)
    Notice()
    val code = typed
    val visitCode = state.visitCode
    when {
        scanning -> ScanCode(
            onType = {
                scanning = false
                if (graph.devices.typedCode.value == null) graph.devices.typedCode.value = ""
            },
            onCancel = {
                scanning = false
                graph.devices.typedCode.value = null
            },
        )
        code != null -> CodeEntry(state, code, onScan = { scanning = true }) { connected ->
            graph.devices.typedCode.value = null
            // Nothing else to do here for somebody who came to hear.
            if (connected && graph.auth.active.value == null) onDone()
        }
        visitCode != null -> VisitCode(visitCode)
        state.enabled -> {
            VolumeRow(state)
            MyDevices(state, onPicked = onDone)
            SharedDevices(state, onScan = { scanning = true })
        }
        else -> {
            Body(
                t("Play music on another device that has Kultr open, and use this one as its remote control: skip, seek, change the volume and the queue from here. Turn it on here and on your other devices."),
            )
            Small(privacy())
            EnterCode()
        }
    }
}

/** The switch, right in the player. */
@Composable
private fun OnOff(state: DevicesState) {
    val center = KultrApp.graph.devices.center
    val colors = Kultr.colors
    val title = t("Konnekt")
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Kultr.radii.lg))
            .background(colors.sand)
            .toggleable(state.enabled, role = Role.Switch, onValueChange = center::setEnabled)
            .semantics { contentDescription = title }
            .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(if (state.enabled) t("Konnekt is on") else t("Konnekt is off"), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = colors.ink)
            if (state.enabled && state.visits.isNotEmpty()) Small(t("Turning it off disconnects shared devices."))
        }
        Switch(checked = state.enabled, onCheckedChange = null)
    }
}

/** What there is to say meanwhile: the messages at the bottom of the screen are behind the sheet. */
@Composable
private fun Notice() {
    var message by remember { mutableStateOf<UiMessage?>(null) }
    LaunchedEffect(Unit) {
        KultrApp.graph.messages.messages.collectLatest {
            message = it
            delay(if (it.long) 9_000 else 4_000)
            message = null
        }
    }
    message?.let {
        val colors = Kultr.colors
        Text(
            it.text,
            style = MaterialTheme.typography.bodyMedium,
            color = when (it.kind) {
                MessageKind.ERROR -> colors.danger
                MessageKind.WARNING -> colors.warning
                else -> colors.ink
            },
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

private fun privacy(): String =
    t("Your devices talk through Kultr’s own messenger, which runs at Cloudflare. What they say is encrypted, so only your devices can read it. The messenger only sees that devices connect, when, and from which internet address. Your music never goes through it, and your server’s password only when you sign a new device in with a code, locked for that device alone.")

@Composable
private fun Title(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.headlineSmall, color = Kultr.colors.ink, modifier = modifier)
}

@Composable
internal fun Body(text: String) {
    Text(text, style = MaterialTheme.typography.bodyLarge, color = Kultr.colors.ink2)
}

@Composable
internal fun Small(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = Kultr.colors.ink3)
}

@Composable
private fun MyDevices(state: DevicesState, onPicked: () -> Unit) {
    val graph = KultrApp.graph
    val player by graph.player.state.collectAsStateWithLifecycle()
    val mine = state.devices.filter { it.visit == null }
    val away = if (state.phase == DevicePhase.READY) state.known.filter { known -> mine.none { it.id == known.id } } else emptyList()
    val picked by rememberUpdatedState(onPicked)
    val before = remember { state.controlling }
    LaunchedEffect(state.controlling) { if (state.controlling != null && state.controlling != before) picked() }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Heading(t("My devices"))
        DeviceRow(
            icon = Icons.Rounded.PhoneAndroid,
            name = state.name,
            hint = if (state.controlling == null && player.isPlaying) t("This device, playing") else t("This device"),
            active = state.controlling == null,
            enabled = state.controlling != null && state.busy == null,
        ) {
            graph.devices.center.playHere()
            onPicked()
        }
        mine.forEach { Pick(it, state) }
        away.forEach { device -> DeviceRow(iconFor(device.os), device.name, t("Kultr isn’t open there"), enabled = false) {} }
    }
    Linking(state, alone = mine.isEmpty() && away.isEmpty())
}

/** Devices that aren't the person's own, connected with a code until one of the two ends it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SharedDevices(state: DevicesState, onScan: () -> Unit) {
    val center = KultrApp.graph.devices.center
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Heading(t("Shared devices"))
        state.visits.forEach { visit ->
            val device = state.devices.firstOrNull { it.visit == visit.id }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (device != null) {
                    Pick(device, state, Modifier.weight(1f))
                } else {
                    DeviceRow(
                        icon = iconFor(visit.peer.os),
                        name = visit.peer.name,
                        hint = if (visit.asleep) t("Kultr isn’t open there right now") else t("Connecting…"),
                        modifier = Modifier.weight(1f),
                        enabled = false,
                    ) {}
                }
                Disconnect(visit)
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (state.visits.isEmpty()) {
            Small(t("Play your music on somebody else’s device, or theirs on this one. One of you shows a code, the other scans it or types it in. It works on other networks too, and nobody needs the other’s login."))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill(t("Show a code"), icon = Icons.Rounded.QrCode2, onClick = center::showVisitCode)
            if (hasCamera()) Pill(t("Scan a code"), icon = Icons.Rounded.QrCodeScanner, onClick = onScan)
            EnterCode()
        }
    }
}

/** The ✕ beside a shared device's name. */
@Composable
private fun Disconnect(visit: VisitShown) {
    IconButton(onClick = { KultrApp.graph.devices.center.disconnect(visit.id) }) {
        Icon(Icons.Rounded.Close, contentDescription = t("Disconnect %@", visit.peer.name), tint = Kultr.colors.ink2)
    }
}

/** A device to pick: the music moves there, or this phone becomes its remote control. */
@Composable
private fun Pick(device: LinkedDevice, state: DevicesState, modifier: Modifier = Modifier) {
    DeviceRow(
        icon = iconFor(device.os),
        name = device.name,
        hint = hintFor(device),
        modifier = modifier,
        active = state.controlling == device.id,
        busy = state.busy == device.id,
        enabled = state.busy == null && state.controlling != device.id,
    ) { KultrApp.graph.devices.center.playOn(device.id) }
}

private fun hintFor(device: LinkedDevice): String {
    val song = device.state?.song ?: return t("Ready")
    val title = song.a?.takeIf { it.isNotEmpty() }?.let { "${song.t} · $it" } ?: song.t
    return if (device.isPlaying) t("Playing: %@", title) else t("Paused: %@", title)
}

@Composable
private fun DeviceRow(
    icon: ImageVector,
    name: String,
    hint: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    busy: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = Kultr.colors
    Row(
        modifier
            .fillMaxWidth()
            .alpha(if (enabled || active || busy) 1f else 0.5f)
            .clip(RoundedCornerShape(Kultr.radii.lg))
            .background(if (active) colors.accentSoft else Color.Transparent)
            .semantics { selected = active }
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = if (active) colors.accent else colors.ink2)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = if (active) colors.accent else colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(hint, style = MaterialTheme.typography.bodySmall, color = colors.ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (busy) {
            CircularProgressIndicator(color = colors.accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
        } else if (active) {
            Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
        }
    }
}

/** The controlled device's volume, or this phone's own, which the other devices can change too. */
@Composable
private fun VolumeRow(state: DevicesState) {
    val graph = KultrApp.graph
    val colors = Kultr.colors
    val own by graph.volume.percent.collectAsStateWithLifecycle()
    // On a Cast receiver, or a device that can't change it, there is nothing to set.
    val shown = (if (state.controlling == null) own.takeIf { graph.player.own.volume != null } else state.volume) ?: return
    val title = if (state.controlling == null) t("Volume on this device") else t("Volume on %@", state.controlledName ?: t("The other device"))
    Column {
        Row {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = colors.ink, modifier = Modifier.weight(1f))
            Text("$shown%", style = MaterialTheme.typography.bodyMedium, color = colors.ink3)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Rounded.VolumeDown, contentDescription = null, tint = colors.ink3, modifier = Modifier.size(20.dp))
            Slider(
                value = shown.toFloat(),
                onValueChange = { graph.devices.center.setVolume(it.roundToInt()) },
                valueRange = 0f..100f,
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp).semantics { contentDescription = title },
            )
            Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null, tint = colors.ink3, modifier = Modifier.size(20.dp))
        }
    }
}

// ---------------------------------------------------------------- linking --

/** Where linking the person's own devices stands, and what can be done about it: used in the sheet and in Settings. */
@Composable
private fun Linking(state: DevicesState, alone: Boolean) {
    val center = KultrApp.graph.devices.center
    val local = KultrApp.graph.auth.active.collectAsStateWithLifecycle().value?.local == true
    var confirming by remember { mutableStateOf(false) }
    WhileShown(center::hideCode)

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        when (state.phase) {
            DevicePhase.OFF -> Small(t("To link your own devices, sign in to a server or choose a music folder first."))
            DevicePhase.CONNECTING -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(color = Kultr.colors.accent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Small(t("Connecting…"))
            }
            DevicePhase.OFFLINE -> Small(t("No connection to the other devices right now. Kultr keeps trying."))
            DevicePhase.CONFIRMING -> Small(t("One of your devices let this one in."))
            DevicePhase.DENIED -> {
                Small(t("This device was not allowed."))
                Pill(t("Ask again"), onClick = { center.askAgain() })
            }
            DevicePhase.ASKING -> {
                val number = state.number
                Body(
                    when {
                        number != null -> t("One of your linked devices has to let this one in. Kultr asks there now; allow it if it shows this number:")
                        state.unanswered -> t("Your linked devices don’t answer. This works once Kultr is up to date on them too.")
                        state.company -> t("Asking your linked devices…")
                        else -> t("One of your linked devices has to let this one in. Open Kultr there.")
                    },
                )
                if (number != null) Big(ConnectCrypto.showNumber(number))
                EnterCode()
                if (!local) TextButton(onClick = { confirming = true }) { Text(t("I don’t have those devices any more"), color = Kultr.colors.ink2) }
            }
            DevicePhase.UNLINKED, DevicePhase.READY -> Linked(state, local, alone)
        }
    }
    if (confirming) {
        ConfirmDialog(
            title = t("Start new"),
            body = t("Start a new group with only this device? Your other devices will have to be allowed here again."),
            confirm = t("Start new"),
            onConfirm = { center.startOver() },
            onDismiss = { confirming = false },
        )
    }
}

@Composable
private fun EnterCode() = Pill(t("Enter a code"), icon = Icons.Rounded.Keyboard, onClick = { KultrApp.graph.devices.openCodeEntry() })

@Composable
private fun Linked(state: DevicesState, local: Boolean, alone: Boolean) {
    val center = KultrApp.graph.devices.center
    val code = state.code
    if (code != null) {
        Body(t("On your other device, turn on Konnekt, choose “Enter a code” and type this. It links the two for good. It works for ten minutes, while this stays open."))
        Big(ConnectCrypto.showCode(code))
        Pill(t("Done"), onClick = { center.hideCode() })
        return
    }
    if (alone) {
        Small(
            if (local) {
                t("No other device yet. Turn on Konnekt on your other devices too, and link them with a code.")
            } else {
                t("No other device yet. Turn on Konnekt on your other devices too: those signed in to the same Navidrome account find each other. Any other one is linked with a code.")
            },
        )
    }
    Pill(t("Link a device of yours"), icon = Icons.Rounded.Link, onClick = { center.showCode() })
}

// ------------------------------------------------------------- letting in --

/** "Allow this device?", wherever Kultr is at the moment. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AllowDevice(request: JoinRequest) {
    val center = KultrApp.graph.devices.center
    Title(t("Allow this device?"))
    Body(
        t("“%@” wants to be linked for Konnekt. Your devices can then see what the others play and control them. Allow it only if it is yours and shows this number:", request.name),
    )
    Big(ConnectCrypto.showNumber(request.number))
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Pill(t("Don’t allow"), onClick = { center.answer(request.q, allow = false) })
        Pill(t("Allow"), icon = Icons.Rounded.Check, accent = true, onClick = { center.answer(request.q, allow = true) })
    }
}

/** "Did you just allow this device?", on the one that was let in. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConfirmLink(number: String) {
    val center = KultrApp.graph.devices.center
    Title(t("Did you just allow this device?"))
    Body(t("A device let this one in for Konnekt. Say yes only if you pressed “Allow” there yourself, and it showed this number:"))
    Big(ConnectCrypto.showNumber(number))
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Pill(t("No"), onClick = { center.confirmLink(false) })
        Pill(t("Yes, link it"), icon = Icons.Rounded.Check, accent = true, onClick = { center.confirmLink(true) })
    }
}

// --------------------------------------------------------------- settings --

/** Settings → Konnekt. */
@Composable
fun DevicesSettings() {
    val center = KultrApp.graph.devices.center
    val state = rememberDevices()
    var removing by remember { mutableStateOf<KnownDevice?>(null) }
    SettingRow(
        t("Konnekt"),
        hint = t("Play music on another device that has Kultr open, or let other devices control this one."),
        onClick = { center.setEnabled(!state.enabled) },
    ) { Switch(checked = state.enabled, onCheckedChange = { center.setEnabled(it) }) }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Small(privacy())
        if (state.enabled) {
            NameField(state.name)
            if (state.phase == DevicePhase.READY && state.known.isNotEmpty()) {
                Column {
                    Heading(t("Linked devices"))
                    state.known.forEach { device ->
                        KnownRow(device, connected = state.devices.any { it.id == device.id }, onRemove = { removing = device })
                    }
                }
            }
            Linking(state, alone = state.known.isEmpty())
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Heading(t("Shared devices"))
                Small(t("Somebody else’s devices, connected with a code until one of you disconnects."))
                state.visits.forEach { visit ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Icon(iconFor(visit.peer.os), contentDescription = null, tint = Kultr.colors.accent)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(visit.peer.name, style = MaterialTheme.typography.bodyLarge, color = Kultr.colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Small(if (visit.here) t("Connected") else t("Kultr isn’t open there right now"))
                        }
                        Disconnect(visit)
                    }
                }
                Pill(t("Open Konnekt"), icon = Icons.Rounded.Devices, onClick = { KultrApp.graph.devices.sheetOpen.value = true })
            }
            Small(
                t("Your other devices reach this phone while Kultr is open or playing, and for about ten minutes after a pause. Music that plays on another device has no controls on the lock screen."),
            )
        }
    }
    removing?.let { device ->
        ConfirmDialog(
            title = t("Remove %@?", device.name),
            body = t("It can’t see or control your other devices any more. Devices that don’t have Kultr open right now have to be allowed once more."),
            confirm = t("Remove"),
            onConfirm = { center.removeDevice(device.id) },
            onDismiss = { removing = null },
        )
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = Kultr.colors.ink2)
}

@Composable
private fun NameField(name: String) {
    var typed by remember(name) { mutableStateOf(name) }
    val latest by rememberUpdatedState(typed)
    fun save() {
        if (latest.trim() != KultrApp.graph.devices.state.value.name) KultrApp.graph.devices.center.rename(latest)
    }
    // Also when the page is left without pressing Done.
    DisposableEffect(Unit) { onDispose { save() } }
    OutlinedTextField(
        value = typed,
        onValueChange = { typed = it },
        label = { Text(t("Name of this device")) },
        supportingText = { Text(t("What your other devices call it.")) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = {
            save()
            defaultKeyboardAction(ImeAction.Done)
        }),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun KnownRow(device: KnownDevice, connected: Boolean, onRemove: () -> Unit) {
    val colors = Kultr.colors
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(iconFor(device.os), contentDescription = null, tint = colors.accent)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(device.name, style = MaterialTheme.typography.bodyLarge, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Small(if (connected) t("Connected") else t("Kultr isn’t open there"))
        }
        IconButton(onClick = onRemove) { Icon(Icons.Rounded.Delete, contentDescription = t("Remove %@", device.name), tint = colors.ink3) }
    }
}
