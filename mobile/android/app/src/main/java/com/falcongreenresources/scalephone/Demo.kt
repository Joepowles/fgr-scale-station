package com.falcongreenresources.scalephone

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The app without a PC: a make-believe scale with a truck rolling on, for
 * trying the alarm and for app reviewers, who cannot reach the office's PC.
 * It rings the real alarm and posts the real notification, updated with the
 * weight as the real one is; nothing goes on the list of alerts.
 */
object Demo {
    const val PC = "Demo PC"

    /** The weights a truck goes through, a reading each half second. */
    val rollOn = listOf(0, 0, 400, 3_200, 9_800, 18_500, 31_000, 44_600, 58_900, 68_200, 71_900, 72_400, 72_340, 72_340, 72_340, 72_340)

    fun picture(context: Context) = BitmapFactory.decodeResource(context.resources, R.drawable.demo_truck)
}

@Composable
fun DemoScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picture = remember { Demo.picture(context) }
    var status by remember { mutableStateOf(demoStatus(0, "empty")) }
    var said by remember { mutableStateOf("Tap the button and keep the phone in your hand or pocket: in a few seconds a truck pulls on.") }
    var running by remember { mutableStateOf<Job?>(null) }

    fun start() {
        running?.cancel()
        running = scope.launch {
            val threshold = Store.choices.arrivalWeight
            var alerted: Pair<Int, Received>? = null
            said = "Waiting for a truck…"
            delay(3_000)
            for (w in Demo.rollOn) {
                status = demoStatus(w, if (w == 0) "empty" else "arriving")
                if (alerted == null && w >= threshold) {
                    // As the PC does: the alert the moment it passes the weight.
                    val r = Received(
                        at = System.currentTimeMillis(), pc = Demo.PC, ruleId = AlertChoices.RULE_ARRIVAL,
                        title = "Truck on the scale (demo)", message = "${formatWeight(w.toDouble(), "lb")} on the scale",
                    )
                    if (Store.choices.arrival) Alarm.ring(context)
                    val id = Notifier.alert(context, r)
                    Notifier.withPicture(context, r, id, picture)
                    alerted = id to r
                    said = "Truck alert! Tap \"Got it\" on the notification, or open it, to stop the alarm."
                }
                delay(500)
            }
            status = demoStatus(72_340, "weighed")
            // Settled: the same notification now says what the truck weighs.
            alerted?.let { (id, r) -> Notifier.rewrite(context, r.copy(message = "72,340 lb weighed"), id, picture) }
            said = "Weighed: the notification now shows the truck's weight. Tap the button to run it again."
            delay(8_000)
            status = demoStatus(0, "empty")
            running = null
        }
    }

    DisposableEffect(Unit) { onDispose { running?.cancel() } }

    Column(Modifier.fillMaxSize()) {
        TopBar("Demo", onBack = onBack)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "A pretend scale, to try the app without the office PC. It goes off with the buzz and sound chosen in Settings.",
                color = Muted,
            )
            WeightCard(status)
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Image(picture.asImageBitmap(), "Demo camera picture", Modifier.fillMaxWidth().aspectRatio(16f / 9f), contentScale = ContentScale.Crop)
            }
            Text(said)
            Button(onClick = ::start, enabled = running == null, modifier = Modifier.fillMaxWidth()) { Text("A truck pulls on") }
            OutlinedButton(onClick = { Alarm.stop(context) }, modifier = Modifier.fillMaxWidth()) { Text("Stop the alarm") }
        }
    }
}

private fun demoStatus(weight: Int, phase: String) =
    JSONObject().put("weight", weight).put("unit", "lb").put("connected", true).put("phase", phase)
