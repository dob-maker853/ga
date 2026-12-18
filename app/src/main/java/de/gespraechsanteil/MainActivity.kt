package de.gespraechsanteil

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { MainScreen() }
            }
        }
    }
}

private val speakerColors = listOf(
    Color(0xFF2E7DD7), Color(0xFFE8833A), Color(0xFF3BA272), Color(0xFFC2416B),
    Color(0xFF7E5BD6), Color(0xFF9A7B2E), Color(0xFF2AA5B8), Color(0xFF6B7280),
)

private const val MAX_CUSTOM_SPEAKERS = 20

private fun colorFor(id: Int) = speakerColors[(id - 1).mod(speakerColors.size)]

private fun formatTime(sec: Double): String {
    val s = sec.roundToInt()
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen() {
    val ctx = LocalContext.current
    val state by Session.state.collectAsStateWithLifecycle()
    var renaming by remember { mutableStateOf<SpeakerShare?>(null) }
    var showSettings by remember { mutableStateOf(false) }

    val permissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) ListeningService.start(ctx)
    }

    fun toggle() {
        if (state.running) { ListeningService.stop(ctx); return }
        val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) ListeningService.start(ctx) else launcher.launch(permissions)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    TextButton(onClick = { showSettings = true }, enabled = !state.running) {
                        Text("Einstellungen")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).padding(horizontal = 16.dp).fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StatusLine(state)
            Spacer(Modifier.height(12.dp))
            ShareBar(state.speakers)
            Spacer(Modifier.height(16.dp))

            if (state.speakers.isEmpty()) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(
                        if (state.running) "Warte auf die ersten Wortbeiträge …"
                        else "Lege das Handy in die Mitte und tippe auf „Start“.\n" +
                            "Die Zuordnung läuft komplett auf dem Gerät; es wird nichts gespeichert.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.speakers, key = { it.id }) { s ->
                        SpeakerRow(s, active = state.speechNow && s.id == state.lastSpeakerId) {
                            renaming = s
                        }
                    }
                    item {
                        Text(
                            "Tippe auf eine Person, um sie anzuhören, umzubenennen oder mit einer anderen zusammenzulegen.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }

            state.error?.let {
                Text("Fehler: $it", color = MaterialTheme.colorScheme.error)
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = { Session.reset() },
                    enabled = !state.running && state.elapsedSeconds > 0,
                    modifier = Modifier.weight(1f).height(56.dp),
                ) { Text("Zurücksetzen") }
                Button(
                    onClick = ::toggle,
                    enabled = !state.loadingModels,
                    modifier = Modifier.weight(2f).height(56.dp),
                ) {
                    Text(
                        when {
                            state.loadingModels -> "Lade Modelle …"
                            state.running -> "Stopp"
                            state.elapsedSeconds > 0 -> "Fortsetzen"
                            else -> "Start"
                        },
                        fontSize = 18.sp,
                    )
                }
            }
        }
    }

    renaming?.let { s -> EditSpeakerDialog(s, state.speakers) { renaming = null } }
    if (showSettings) SettingsDialog { showSettings = false }
}

@Composable
private fun StatusLine(state: SessionState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        val color = when {
            !state.running -> MaterialTheme.colorScheme.outline
            state.speechNow -> Color(0xFF3BA272)
            else -> Color(0xFFE8833A)
        }
        Box(Modifier.size(12.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(8.dp))
        Text(
            when {
                !state.running -> "Pausiert"
                state.speechNow -> "Sprache erkannt"
                else -> "Hört zu"
            } + "  ·  Dauer ${formatTime(state.elapsedSeconds)}" +
                "  ·  Redezeit ${formatTime(state.speakers.sumOf { it.seconds })}",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** Gestapelter Balken mit allen Anteilen. */
@Composable
private fun ShareBar(speakers: List<SpeakerShare>) {
    Row(
        Modifier.fillMaxWidth().height(28.dp).clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        speakers.filter { it.percent > 0 }.forEach { s ->
            Box(
                Modifier.weight(s.percent.toFloat()).fillMaxHeight().background(colorFor(s.id))
            )
        }
    }
}

@Composable
private fun SpeakerRow(s: SpeakerShare, active: Boolean, onClick: () -> Unit) {
    val progress by animateFloatAsState((s.percent / 100).toFloat(), label = "share")
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (active) colorFor(s.id).copy(alpha = 0.18f)
            else MaterialTheme.colorScheme.surfaceContainer
        ),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(14.dp).clip(CircleShape).background(colorFor(s.id)))
                Spacer(Modifier.width(10.dp))
                Text(s.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(
                    "%.0f %%".format(s.percent),
                    fontSize = 28.sp, fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { progress },
                color = colorFor(s.id),
                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                drawStopIndicator = {},
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Redezeit ${formatTime(s.seconds)}" + if (active) "  ·  spricht gerade" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EditSpeakerDialog(s: SpeakerShare, all: List<SpeakerShare>, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(s.name) }
    var mergeOpen by remember { mutableStateOf(false) }
    val others = all.filter { it.id != s.id }
    val close = { SamplePlayer.stop(); onDismiss() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Person bearbeiten") },
        text = {
            Column {
                OutlinedButton(
                    onClick = { Session.sampleOf(s.id)?.let(SamplePlayer::play) },
                    enabled = s.hasSample,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (s.hasSample) "▶  Hörprobe anhören" else "Noch keine Hörprobe") }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    text, { text = it }, singleLine = true,
                    label = { Text("Name") },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (others.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = { mergeOpen = !mergeOpen }) {
                        Text(if (mergeOpen) "Zusammenlegen ▲" else "Ist dieselbe Person wie … ▼")
                    }
                    if (mergeOpen) {
                        Text(
                            "„${s.name}“ wird der gewählten Person zugeschlagen, " +
                                "die Redezeit wird addiert.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        others.forEach { o ->
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    // Eingetippten Namen nicht verlieren
                                    if (text != s.name) Session.rename(s.id, text)
                                    Session.merge(intoId = o.id, fromId = s.id)
                                    close()
                                }.padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(12.dp).clip(CircleShape).background(colorFor(o.id)))
                                Spacer(Modifier.width(8.dp))
                                Text(o.name, modifier = Modifier.weight(1f))
                                if (o.hasSample) {
                                    TextButton(onClick = {
                                        Session.sampleOf(o.id)?.let(SamplePlayer::play)
                                    }) { Text("▶") }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { Session.rename(s.id, text); close() }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Abbrechen") } },
    )
}

@Composable
private fun SettingsDialog(onDismiss: () -> Unit) {
    val tracker = Session.tracker
    var threshold by remember { mutableFloatStateOf(tracker.threshold) }
    var maxSpeakers by remember { mutableIntStateOf(tracker.maxSpeakers) }
    var customText by remember {
        mutableStateOf(if (tracker.maxSpeakers in listOf(0, 2, 3, 4, 5, 6)) "" else "${tracker.maxSpeakers}")
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Einstellungen") },
        text = {
            Column {
                Text("Anzahl Personen", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Ist die Zahl bekannt, wird die Zuordnung deutlich robuster.",
                    style = MaterialTheme.typography.bodySmall,
                )
                val presets = listOf(0, 2, 3, 4, 5, 6)
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    presets.forEach { n ->
                        FilterChip(
                            selected = maxSpeakers == n,
                            onClick = { maxSpeakers = n; customText = "" },
                            label = { Text(if (n == 0) "Auto" else "$n") },
                        )
                    }
                }
                OutlinedTextField(
                    value = customText,
                    onValueChange = { v ->
                        customText = v.filter(Char::isDigit).take(2)
                        customText.toIntOrNull()?.takeIf { it in 1..MAX_CUSTOM_SPEAKERS }
                            ?.let { maxSpeakers = it }
                    },
                    label = { Text("Eigene Anzahl (1–$MAX_CUSTOM_SPEAKERS)") },
                    isError = customText.isNotEmpty() &&
                        customText.toIntOrNull()?.let { it in 1..MAX_CUSTOM_SPEAKERS } != true,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                )
                Spacer(Modifier.height(8.dp))
                Text("Ähnlichkeitsschwelle: %.2f".format(threshold), style = MaterialTheme.typography.titleSmall)
                Text(
                    "Niedriger = Stimmen werden eher zusammengefasst; höher = eher getrennt " +
                        "(werden zu viele Personen erkannt → Wert senken).",
                    style = MaterialTheme.typography.bodySmall,
                )
                Slider(threshold, { threshold = it }, valueRange = 0.30f..0.75f, steps = 8)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                synchronized(tracker) {
                    tracker.threshold = threshold
                    tracker.maxSpeakers = maxSpeakers
                }
                onDismiss()
            }) { Text("Übernehmen") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}
