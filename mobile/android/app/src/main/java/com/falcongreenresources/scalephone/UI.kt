package com.falcongreenresources.scalephone

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.text.DateFormat
import java.util.Date

private val Green = Color(0xFF34D399)
private val Amber = Color(0xFFFBBF24)
internal val Muted = Color(0xFF9CA3AF)

@Composable
fun FalconTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFF10B981),
            onPrimary = Color.Black,
            background = Color(0xFF0B1210),
            surface = Color(0xFF0B1210),
            surfaceVariant = Color(0xFF14201C),
        ),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.safeDrawingPadding()) { content() }
        }
    }
}

@Composable
internal fun TopBar(title: String, onBack: (() -> Unit)? = null, action: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
        } else {
            Spacer(Modifier.width(8.dp))
        }
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        action()
    }
}

@Composable
private fun Section(title: String) {
    Text(title, color = Green, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 20.dp, bottom = 6.dp))
}

// ---------------------------------------------------------------- Home

@Composable
fun HomeScreen(focusCamera: Boolean, onFocusDone: () -> Unit, onSettings: () -> Unit, onPair: () -> Unit) {
    val state by Live.state.collectAsState()
    val status by Live.status.collectAsState()
    val camera by Live.camera.collectAsState()
    val received by Store.received.collectAsState()
    var bigPicture by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize()) {
        TopBar("Falcon Scale") {
            IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, contentDescription = "Settings") }
        }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                val ok = state is LinkState.Connected
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(if (ok) Green else Amber, RoundedCornerShape(5.dp)))
                    Spacer(Modifier.width(8.dp))
                    Text(state.summary, color = if (ok) Color.White else Amber, style = MaterialTheme.typography.bodyMedium)
                }
                if (state is LinkState.NotPaired || state is LinkState.Refused) {
                    Button(onClick = onPair, modifier = Modifier.padding(top = 12.dp)) { Text("Pair with a PC") }
                }
            }
            if (state is LinkState.Connected) {
                item { WeightCard(status) }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        LiveCamera(camera, Modifier.fillMaxWidth().aspectRatio(16f / 9f).clickable { bigPicture = LIVE })
                    }
                }
            }
            if (received.isNotEmpty()) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Alerts", style = MaterialTheme.typography.titleSmall, color = Green, modifier = Modifier.weight(1f))
                        TextButton(onClick = { Store.clearReceived() }) { Text("Clear") }
                    }
                }
                items(received, key = { it.at }) { r -> ReceivedRow(r) { r.picture?.let { bigPicture = it } } }
            } else if (state is LinkState.Connected) {
                item { Text("No alerts yet. When a truck pulls onto the scale it shows here, with the camera's picture.", color = Muted) }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    LaunchedEffect(focusCamera) {
        if (focusCamera) {
            bigPicture = LIVE
            onFocusDone()
        }
    }
    bigPicture?.let { which ->
        Dialog(onDismissRequest = { bigPicture = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box(Modifier.fillMaxSize().background(Color.Black).clickable { bigPicture = null }, contentAlignment = Alignment.Center) {
                if (which == LIVE) {
                    LiveCamera(camera, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                } else {
                    rememberPicture(which)?.let { Image(it, null, Modifier.fillMaxWidth(), contentScale = ContentScale.Fit) }
                }
                Text("Tap to close", color = Muted, modifier = Modifier.align(Alignment.BottomCenter).padding(24.dp))
            }
        }
    }
}

private const val LIVE = "live"

@Composable
internal fun WeightCard(status: org.json.JSONObject?) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            if (status == null) {
                Text("No scale on this PC", color = Muted)
                return@Column
            }
            val unit = status.optString("unit", "lb")
            val weight = if (status.isNull("weight")) null else status.optDouble("weight")
            val connected = status.optBoolean("connected")
            Text(
                weight?.let { formatWeight(it, unit) } ?: "—",
                fontSize = 44.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (connected) Color.White else Muted,
            )
            val phase = when (status.optString("phase")) {
                "arriving" -> "A truck is coming on"
                "weighed" -> "Weighed"
                "moving" -> "Weighed, moving"
                "empty" -> "Empty"
                else -> ""
            }
            Text(if (connected) phase else "The scale is not sending", color = if (connected) Muted else Amber)
        }
    }
}

@Composable
private fun ReceivedRow(r: Received, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        val picture = r.picture?.let { rememberPicture(it) }
        Box(Modifier.size(width = 96.dp, height = 54.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(6.dp))) {
            picture?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(r.title, fontWeight = FontWeight.SemiBold, color = if (r.loud) Green else Color.White)
            Text(r.message, style = MaterialTheme.typography.bodySmall)
            Text("${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(r.at))} · ${r.pc}", style = MaterialTheme.typography.bodySmall, color = Muted)
        }
    }
}

@Composable
private fun rememberPicture(path: String): ImageBitmap? {
    var bitmap by remember(path) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(path) {
        bitmap = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(path)?.asImageBitmap() }
    }
    return bitmap
}

/** The camera live from the PC (phones.rs /live), a few frames a second. */
@Composable
fun LiveCamera(access: CameraAccess?, modifier: Modifier) {
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(access) {
        frame = null
        if (access == null) {
            problem = "This PC can't send the camera (an older version of the app?)"
            return@LaunchedEffect
        }
        problem = null
        while (isActive) {
            runCatching {
                coroutineScope {
                    val url = URL("${access.base}/live")
                    val c = (access.network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                    c.connectTimeout = 4_000
                    c.readTimeout = 15_000
                    c.setRequestProperty("Authorization", "Bearer ${access.token}")
                    // Leaving the screen ends the blocking read.
                    val closer = launch { try { awaitCancellation() } finally { c.disconnect() } }
                    withContext(Dispatchers.IO) {
                        when (c.responseCode) {
                            200 -> {
                                val reader = MjpegReader(c.inputStream)
                                while (isActive) {
                                    val jpeg = reader.next() ?: break
                                    decodeJpeg(jpeg)?.let { frame = it.asImageBitmap(); problem = null }
                                }
                            }
                            404 -> problem = "No camera is set up on the PC"
                            else -> problem = "The camera isn't answering (${c.responseCode})"
                        }
                    }
                    closer.cancel()
                }
            }.onFailure { if (frame == null) problem = "Can't reach the camera" }
            delay(3_000)
        }
    }
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        frame?.let { Image(it, contentDescription = "The scale camera, live", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        if (frame == null) {
            if (problem == null) CircularProgressIndicator() else Text(problem!!, color = Muted, modifier = Modifier.padding(16.dp))
        }
    }
}

// ---------------------------------------------------------------- Settings

@Composable
fun SettingsScreen(onBack: () -> Unit, onPair: () -> Unit, onDemo: () -> Unit) {
    val context = LocalContext.current
    var choices by remember { mutableStateOf(Store.choices) }
    var style by remember { mutableStateOf(Store.style) }
    var weightText by remember { mutableStateOf(choices.arrivalWeight.toString()) }
    val version by Store.version.collectAsState()
    val pcs = remember(version) { Store.pcs() }

    fun setChoices(c: AlertChoices) { choices = c; Store.choices = c }
    fun setStyle(s: AlarmStyle, preview: Boolean = false) {
        style = s
        Store.style = s
        if (preview) Alarm.ring(context, s.copy(repeat = "once", throughSilent = true))
    }

    val pickSound = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        @Suppress("DEPRECATION")
        val uri = result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        if (uri != null) setStyle(style.copy(tone = Tone.PHONE_PREFIX + uri), preview = true)
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("Settings", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Section("Tell me when")
            SwitchRow("A truck pulls onto the scale", "The moment the weight goes over the amount below, before it settles", choices.arrival) {
                setChoices(choices.copy(arrival = it))
            }
            OutlinedTextField(
                value = weightText,
                onValueChange = { text ->
                    weightText = text.filter(Char::isDigit).take(6)
                    weightText.toIntOrNull()?.takeIf { it >= 50 }?.let { setChoices(choices.copy(arrivalWeight = it)) }
                },
                label = { Text("Counts as a truck over (lb)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                enabled = choices.arrival,
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
            SwitchRow("A truck is weighed", "When the scale settles: an ordinary notification", choices.weighed) {
                setChoices(choices.copy(weighed = it))
            }
            SwitchRow("The scale stops sending", "No reading for a minute: an ordinary notification", choices.scaleOffline) {
                setChoices(choices.copy(scaleOffline = it))
            }

            Section("Truck alert: buzz")
            Text("Tap one to feel it.", color = Muted, style = MaterialTheme.typography.bodySmall)
            Buzz.all.forEach { b ->
                RadioRow(b.name, style.buzz == b.id) {
                    val chosen = style.copy(buzz = b.id)
                    setStyle(chosen)
                    Alarm.ring(context, chosen.copy(tone = Tone.NONE, repeat = "once", throughSilent = true))
                }
            }

            Section("Truck alert: sound")
            Tone.all.forEach { t ->
                RadioRow(t.name, style.tone == t.id) { setStyle(style.copy(tone = t.id), preview = true) }
            }
            RadioRow(if (style.tone.startsWith(Tone.PHONE_PREFIX)) "A sound from this phone (chosen)" else "A sound from this phone…", style.tone.startsWith(Tone.PHONE_PREFIX)) {
                pickSound.launch(
                    Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
                        .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALL)
                        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                        .putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Truck alert sound"),
                )
            }

            Section("Truck alert: how long")
            listOf("once" to "Once", "three" to "Three times", "until" to "Until I look at it (up to a minute)").forEach { (id, name) ->
                RadioRow(name, style.repeat == id) { setStyle(style.copy(repeat = id)) }
            }
            SwitchRow(
                "Ring even on silent",
                "Sound and buzz as an alarm does, through silent mode and Do Not Disturb. Off: it follows the phone's ringer (vibrate mode buzzes only).",
                style.throughSilent,
            ) { setStyle(style.copy(throughSilent = it)) }
            OutlinedButton(onClick = {
                Alarm.ring(context, style)
                Notifier.alert(context, Received(System.currentTimeMillis(), "Test", AlertChoices.RULE_ARRIVAL, "Truck on the scale", "A test of the truck alert"))
            }, modifier = Modifier.padding(top = 8.dp)) { Text("Test the truck alert") }

            Section("Keep watching with the app closed")
            BackgroundAdvice(context)

            Section("PCs")
            if (pcs.isEmpty()) Text("Not paired with a PC.", color = Muted)
            pcs.forEach { pc ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(pc.name)
                        Text(pc.hosts.joinToString(", "), color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { Store.removePc(pc.name) }) { Text("Forget") }
                }
            }
            OutlinedButton(onClick = onPair) { Text(if (pcs.isEmpty()) "Pair with a PC" else "Pair with another PC") }
            Text(
                "Pair with two or more PCs and the phone carries on through another when one is closed.",
                color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp),
            )
            HorizontalDivider(Modifier.padding(vertical = 20.dp))
            OutlinedButton(onClick = onDemo) { Text("Try the demo") }
            Text(
                "A pretend truck pulls on, to try the alarm without the office PC.",
                color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp),
            )
            TextButton(onClick = {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_URL)))
            }, modifier = Modifier.padding(top = 12.dp)) { Text("Privacy policy") }
            Text("Falcon Scale ${BuildConfigVersion.name(context)}", color = Muted, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun BackgroundAdvice(context: Context) {
    val power = context.getSystemService(PowerManager::class.java)
    var exempt by remember { mutableStateOf(power.isIgnoringBatteryOptimizations(context.packageName)) }
    val notificationsOn = context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()
    if (!notificationsOn) {
        Text("Notifications are off for this app, so alerts can't show.", color = Amber)
        OutlinedButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text("Turn on notifications") }
    }
    if (exempt) {
        Text("Battery: the app may run in the background.", color = Muted)
    } else {
        Text("Battery saving can stop the app in the background, and the alert with it. Let it run:", color = Amber)
        OutlinedButton(onClick = {
            @Suppress("BatteryLife")
            context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
        }) { Text("Allow background use") }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(2_000)
            exempt = power.isIgnoringBatteryOptimizations(context.packageName)
        }
    }
}

@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title)
            Text(detail, color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun RadioRow(title: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected = selected, onClick = onClick).padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Text(title)
    }
}

private object BuildConfigVersion {
    fun name(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull() ?: ""
}

// ---------------------------------------------------------------- Pairing

@Composable
fun PairScreen(link: PairLink?, onDone: () -> Unit, onCancel: () -> Unit, onDemo: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf(link?.hosts?.joinToString(",") ?: "") }
    var code by remember { mutableStateOf(link?.code ?: "") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pcName by remember { mutableStateOf(link?.pc ?: "") }

    fun pair(l: PairLink) {
        busy = true
        error = null
        scope.launch {
            try {
                val pc = pairWith(l, deviceName(context), ::socketOverWifi)
                Store.addPc(pc)
                WatchService.start(context)
                onDone()
            } catch (e: Exception) {
                error = e.message ?: "Pairing failed."
            } finally {
                busy = false
            }
        }
    }

    // Opened from the QR code: pair straight away.
    LaunchedEffect(link) { if (link != null) pair(link) }

    Column(Modifier.fillMaxSize()) {
        TopBar("Pair with a PC", onBack = onCancel)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("On the PC running Falcon Scale Station, open Settings, then Phones. Turn on \"Let phones connect\", save, and tap \"Add a phone\". This phone must be on the same Wi-Fi.")
            Button(onClick = {
                GmsBarcodeScanning.getClient(context).startScan()
                    .addOnSuccessListener { barcode ->
                        val scanned = barcode.rawValue?.let { PairLink.parse(it) }
                        if (scanned == null) {
                            error = "That isn't the Phones tab's code."
                        } else {
                            host = scanned.hosts.joinToString(",")
                            code = scanned.code
                            pcName = scanned.pc
                            pair(scanned)
                        }
                    }
                    .addOnFailureListener { error = "The scanner couldn't start: ${it.message}. Enter the code instead." }
            }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Scan the PC's QR code") }

            Text("Or enter what the PC shows", color = Muted, modifier = Modifier.padding(top = 8.dp))
            OutlinedTextField(
                value = host, onValueChange = { host = it.trim() }, label = { Text("PC address, e.g. 192.168.1.20") },
                singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            OutlinedTextField(
                value = code, onValueChange = { code = it.filter(Char::isDigit).take(6) }, label = { Text("Six-digit code") },
                singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            )
            Button(
                onClick = { pair(PairLink(pcName, host.split(',', ' ').filter(String::isNotBlank), PHONE_PORT, code)) },
                enabled = !busy && code.length == 6 && host.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Pair") }
            if (busy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Text("Pairing${if (pcName.isNotBlank()) " with $pcName" else ""}…")
                }
            }
            error?.let { Text(it, color = Amber) }
            TextButton(onClick = onDemo, modifier = Modifier.padding(top = 16.dp)) { Text("No PC here? Try the demo") }
        }
    }
}

const val PRIVACY_URL = "https://github.com/Joepowles/fgr-scale-station/blob/mobile/mobile/PRIVACY.md"

private fun deviceName(context: Context): String =
    Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
        ?: "${Build.MANUFACTURER} ${Build.MODEL}"

/** Pairing goes over Wi-Fi when the phone is on it, as the alerts do. */
private fun socketOverWifi(host: String, port: Int): Socket {
    val socket = Live.wifi.value?.socketFactory?.createSocket() ?: Socket()
    try {
        socket.connect(InetSocketAddress(host, port), Link.CONNECT_TIMEOUT_MS)
    } catch (e: Exception) {
        socket.close()
        throw e
    }
    return socket
}
