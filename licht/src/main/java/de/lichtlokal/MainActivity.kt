package de.lichtlokal

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import de.lichtlokal.tuya.BulbCodec
import de.lichtlokal.tuya.Diagnosis
import de.lichtlokal.tuya.BulbState
import de.lichtlokal.tuya.DiscoveredDevice
import de.lichtlokal.tuya.Kelvin
import de.lichtlokal.tuya.LightMode
import kotlin.math.roundToInt

/** Versionsnummer der installierten App, z. B. „1.0.63 (7fa70b6)“. */
@Composable
fun appVersion(): String {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    return remember {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { App() }
            }
        }
    }
}

/** Bearbeitungsdialog: entweder eine vorhandene Lampe oder eine neue (ggf. aus der Suche vorbelegt). */
private data class EditRequest(val lamp: Lamp, val isNew: Boolean)

@Composable
fun App(vm: LightsViewModel = viewModel()) {
    val lamps by vm.lamps.collectAsStateWithLifecycle()
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var edit by remember { mutableStateOf<EditRequest?>(null) }
    var showLog by rememberSaveable { mutableStateOf(false) }
    var showCloud by rememberSaveable { mutableStateOf(false) }
    var showFritz by rememberSaveable { mutableStateOf(false) }
    val fritz by vm.fritzConfigured.collectAsStateWithLifecycle()
    val open = lamps.firstOrNull { it.id == openId }

    // Selbstheilung im Hintergrund, solange die App sichtbar ist
    LifecycleStartEffect(vm) {
        vm.startWatching()
        onStopOrDispose { vm.stopWatching() }
    }

    if (showFritz) {
        BackHandler { showFritz = false }
        FritzScreen(vm, onBack = { showFritz = false })
    } else if (showCloud) {
        BackHandler { showCloud = false }
        CloudImportScreen(vm, onBack = { showCloud = false })
    } else if (showLog) {
        BackHandler { showLog = false }
        LogScreen(vm.log, onBack = { showLog = false })
    } else if (open != null) {
        BackHandler { openId = null }
        DetailScreen(
            open, vm.controller(open), onBack = { openId = null }, onEdit = { edit = EditRequest(open, false) },
            onDiagnose = { done -> vm.diagnose(open, done) },
            onApplyVersion = { v -> vm.save(open.copy(version = v), open.id) },
            fritz = fritz,
        )
    } else {
        ListScreen(vm, lamps, onOpen = { openId = it.id }, onEdit = { edit = it }, onLog = { showLog = true }, onCloud = { showCloud = true },
            onFritz = { showFritz = true }, fritz = fritz)
    }

    edit?.let { req ->
        EditDialog(
            initial = req.lamp,
            isNew = req.isNew,
            onDismiss = { edit = null },
            onSave = { vm.save(it, if (req.isNew) null else req.lamp.id); edit = null },
            onDelete = { vm.remove(req.lamp.id); edit = null; openId = null },
        )
    }
}

// ------------------------------------------------------------------------------------ Liste

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ListScreen(
    vm: LightsViewModel,
    lamps: List<Lamp>,
    onOpen: (Lamp) -> Unit,
    onEdit: (EditRequest) -> Unit,
    onLog: () -> Unit,
    onCloud: () -> Unit,
    onFritz: () -> Unit,
    fritz: Boolean,
) {
    val unknown by vm.unknown.collectAsStateWithLifecycle()
    val scanning by vm.scanning.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var menu by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::import)
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri?.let(vm::exportBackup)
    }

    LaunchedEffect(message) {
        message?.let { snackbar.showSnackbar(it); vm.clearMessage() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Licht lokal") },
                actions = {
                    if (scanning) {
                        CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
                    } else {
                        IconButton(onClick = { vm.scan() }) { Icon(Icons.Filled.Search, "Im WLAN suchen") }
                    }
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "Menü") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Schlüssel aus Tuya-Cloud holen") }, onClick = { menu = false; onCloud() })
                        DropdownMenuItem(text = { Text("Lampen sichern (Datei)") }, onClick = {
                            menu = false; exporter.launch("licht-lokal-sicherung.json")
                        })
                        DropdownMenuItem(text = { Text("Sicherung / devices.json laden") }, onClick = {
                            menu = false
                            importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*"))
                        })
                        DropdownMenuItem(text = { Text("Lampe manuell hinzufügen") }, onClick = {
                            menu = false; onEdit(EditRequest(Lamp("", "", ""), true))
                        })
                        DropdownMenuItem(text = { Text("Status aktualisieren") }, onClick = { menu = false; vm.refreshAll() })
                        DropdownMenuItem(text = { Text("Verbindungsprotokoll") }, onClick = { menu = false; onLog() })
                        DropdownMenuItem(text = { Text("FRITZ!Box-Freigabe") }, onClick = { menu = false; onFritz() })
                        DropdownMenuItem(text = { Text("Hilfe: Local Key") }, onClick = { menu = false; help = true })
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { onEdit(EditRequest(Lamp("", "", ""), true)) }) {
                Icon(Icons.Filled.Add, "Lampe hinzufügen")
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (lamps.isEmpty()) {
                item { EmptyHint(onCloud = onCloud, onHelp = { help = true }) }
            } else {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { vm.allSwitch(true) }, Modifier.weight(1f)) { Text("Alle an") }
                        OutlinedButton(onClick = { vm.allSwitch(false) }, Modifier.weight(1f)) { Text("Alle aus") }
                    }
                }
                items(lamps, key = { it.id }) { lamp -> LampCard(lamp, vm.controller(lamp), fritz, onClick = { onOpen(lamp) }) }
            }
            if (unknown.isNotEmpty()) {
                item {
                    Text(
                        "Im WLAN gefunden, noch nicht eingerichtet",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                items(unknown, key = { "u" + it.id }) { d -> UnknownCard(d) { onEdit(EditRequest(Lamp(d.id, "", "", d.ip, d.version), true)) } }
            }
            item {
                Text(
                    "Licht lokal · Version ${appVersion()}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
            item { Spacer(Modifier.height(72.dp)) }
        }
    }

    if (help) HelpDialog { help = false }
}

@Composable
private fun EmptyHint(onCloud: () -> Unit, onHelp: () -> Unit) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Noch keine Lampen eingerichtet", style = MaterialTheme.typography.titleMedium)
            Text(
                "Diese App spricht direkt im WLAN mit deinen Lampen – ohne Tuya-Cloud. Dafür braucht sie einmalig " +
                    "den „Local Key“ jeder Lampe. Den haben deine Lampen schon; die App kann ihn in wenigen Schritten " +
                    "aus der Tuya-Cloud abholen – ohne PC, ohne die Lampen neu zu koppeln.",
            )
            Button(onClick = onCloud) { Text("Lampen einrichten") }
            TextButton(onClick = onHelp) { Text("Andere Wege (devices.json, manuell)") }
        }
    }
}

@Composable
private fun LampCard(lamp: Lamp, controller: LampController, fritz: Boolean, onClick: () -> Unit) {
    val ui by controller.ui.collectAsStateWithLifecycle()
    val st = ui.state
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            LightDot(st, lamp, 40)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(lamp.name.ifBlank { lamp.id }, style = MaterialTheme.typography.titleMedium)
                // Einzelne Aussetzer (Lampe startet neu, Verbindung zurückgesetzt) behebt die App selbst –
                // erst nach mehreren Fehlversuchen in Folge wird der Fehler rot angezeigt.
                // Ohne Strom (am Lichtschalter aus) ist kein Fehler, sondern einfach „aus“.
                val offline = ui.error != null && ui.offline
                val transient = ui.error != null && !offline && ui.failures in 1..2
                Text(
                    when {
                        ui.info != null -> ui.info!!
                        offline -> "Aus – ohne Strom (Lichtschalter?)"
                        transient -> "Verbindung kurz unterbrochen – wird automatisch wiederhergestellt …"
                        ui.error != null -> ui.error!!
                        st == null -> if (ui.loading) "Verbinde …" else "Status unbekannt"
                        !st.on -> "Aus"
                        st.mode == LightMode.COLOUR -> "Farbe · ${(st.value * 100).roundToInt()} %"
                        else -> "Weiß · ${(st.brightness * 100).roundToInt()} %" +
                            if (st.hasTemperature) " · ${Kelvin.fromWarmth(st.warmth, lamp.kelvinMin, lamp.kelvinMax)} K" else ""
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (ui.error != null && !transient && !offline) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                )
            }
            if (ui.loading && ui.info != null) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            } else if (fritz && ui.needsAccess && st == null) {
                // Lampe im Netz, aber stumm: nur diese Lampe kurz freigeben
                TextButton(onClick = { controller.connectViaInternet() }) { Text("Verbinden") }
            } else if (ui.error != null && st == null && !ui.offline) {
                IconButton(onClick = { controller.refresh() }) { Icon(Icons.Filled.Refresh, "Erneut versuchen") }
            } else {
                Switch(checked = st?.on == true, enabled = st != null, onCheckedChange = { controller.switch(it) })
            }
        }
    }
}

@Composable
private fun UnknownCard(d: DiscoveredDevice, onAdd: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth().clickable(onClick = onAdd)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(d.id, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                Text("${d.ip} · Protokoll ${d.version}", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onAdd) { Text("Einrichten") }
        }
    }
}

/** Runder Farbpunkt, der den aktuellen Lichtzustand zeigt. */
@Composable
private fun LightDot(st: BulbState?, lamp: Lamp, sizeDp: Int) {
    val color = previewColor(st, lamp)
    Box(
        Modifier.size(sizeDp.dp).clip(CircleShape).background(color)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
    )
}

private fun previewColor(st: BulbState?, lamp: Lamp): Color = when {
    st == null || !st.on -> Color(0xFF3A3F4B)
    st.mode == LightMode.COLOUR -> {
        val (r, g, b) = BulbCodec.hsvToRgb(st.hue, st.saturation, 0.35f + 0.65f * st.value)
        Color(r, g, b)
    }
    else -> kelvinColor(Kelvin.fromWarmth(if (st.hasTemperature) st.warmth else 0f, lamp.kelvinMin, lamp.kelvinMax))
        .let { c -> val f = 0.45f + 0.55f * st.brightness; Color(c.red * f, c.green * f, c.blue * f) }
}

/** Grobe Annäherung der Lichtfarbe eines Planck-Strahlers (nur für die Vorschau). */
private fun kelvinColor(k: Int): Color {
    val t = ((k - 2000f) / (7000f - 2000f)).coerceIn(0f, 1f)
    val warm = Color(0xFFFFA54F); val neutral = Color(0xFFFFF1E0); val cold = Color(0xFFCADAFF)
    return if (t < 0.5f) lerp(warm, neutral, t * 2) else lerp(neutral, cold, (t - 0.5f) * 2)
}

private fun lerp(a: Color, b: Color, t: Float) =
    Color(a.red + (b.red - a.red) * t, a.green + (b.green - a.green) * t, a.blue + (b.blue - a.blue) * t)

// ------------------------------------------------------------------------------------ Detail

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailScreen(
    lamp: Lamp, controller: LampController, onBack: () -> Unit, onEdit: () -> Unit,
    onDiagnose: ((Diagnosis.Result?) -> Unit) -> Unit, onApplyVersion: (String) -> Unit,
    fritz: Boolean = false,
) {
    val ui by controller.ui.collectAsStateWithLifecycle()
    var diagnosing by remember { mutableStateOf(false) }
    var diagnosis by remember { mutableStateOf<Diagnosis.Result?>(null) }
    var diagnosisFailed by remember { mutableStateOf(false) }
    val st = ui.state
    var tab by rememberSaveable(lamp.id) { mutableStateOf<LightMode?>(null) }
    val mode = tab ?: if (st?.mode == LightMode.COLOUR) LightMode.COLOUR else LightMode.WHITE

    LaunchedEffect(lamp.id) { controller.refresh() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(lamp.name.ifBlank { lamp.id }) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") } },
                actions = {
                    IconButton(onClick = { controller.refresh() }) { Icon(Icons.Filled.Refresh, "Aktualisieren") }
                    IconButton(onClick = onEdit) { Icon(Icons.Filled.Edit, "Bearbeiten") }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LightDot(st, lamp, 72)
                Spacer(Modifier.width(20.dp))
                Text(
                    if (ui.error != null && ui.offline) "Aus (ohne Strom)"
                    else if (st == null) (if (ui.loading) "Verbinde …" else "Keine Verbindung") else if (st.on) "An" else "Aus",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = st?.on == true, enabled = st != null, onCheckedChange = { controller.switch(it) })
            }

            ui.info?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (ui.error != null && ui.offline) {
                Text(
                    "Die Lampe ist nicht erreichbar – vermutlich am Lichtschalter ausgeschaltet. Sobald sie wieder " +
                        "Strom hat, verbindet sich die App von selbst (innerhalb von etwa 30 Sekunden).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (ui.error != null && ui.failures in 1..2) {
                Text(
                    "Verbindung kurz unterbrochen – wird automatisch wiederhergestellt …",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else ui.error?.let {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(it, Modifier.weight(1f), color = MaterialTheme.colorScheme.onErrorContainer)
                        TextButton(onClick = { controller.refresh() }) { Text("Erneut") }
                    }
                }
                if (fritz && ui.needsAccess) {
                    Button(enabled = !ui.loading, onClick = { controller.connectViaInternet() }) {
                        Text("Kurz übers Internet verbinden")
                    }
                }
                OutlinedButton(
                    enabled = !diagnosing && !ui.loading && lamp.ip.isNotBlank(),
                    onClick = {
                        diagnosing = true
                        onDiagnose { r -> diagnosing = false; diagnosis = r; diagnosisFailed = r == null }
                    },
                ) {
                    if (diagnosing) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp)); Text("Prüfe … (bis zu 1 Minute)")
                    } else Text("Verbindung prüfen")
                }
            }

            if (st == null) return@Column

            if (st.hasColour) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = mode == LightMode.WHITE, onClick = {
                        tab = LightMode.WHITE; controller.white(st.brightness, st.warmth)
                    }, label = { Text("Weiß") })
                    FilterChip(selected = mode == LightMode.COLOUR, onClick = {
                        tab = LightMode.COLOUR; controller.colour(st.hue, st.saturation, st.value)
                    }, label = { Text("Farbe") })
                }
            }

            if (mode == LightMode.WHITE || !st.hasColour) WhiteControls(lamp, st, controller)
            else ColourControls(st, controller)
        }
    }
    diagnosis?.let { DiagnosisDialog(it, onApply = onApplyVersion, onDismiss = { diagnosis = null }) }
    if (diagnosisFailed) {
        AlertDialog(
            onDismissRequest = { diagnosisFailed = false },
            title = { Text("Verbindung prüfen") },
            text = { Text("Prüfung nicht möglich – ist eine IP-Adresse eingetragen und das Handy im Heimnetz?") },
            confirmButton = { TextButton(onClick = { diagnosisFailed = false }) { Text("OK") } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiagnosisDialog(r: Diagnosis.Result, onApply: (String) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Verbindung prüfen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(r.summary)
                if (r.portOpen) {
                    Text("Ergebnis je Protokollversion an ${r.host}:", style = MaterialTheme.typography.labelLarge)
                    r.perVersion.forEach { (v, s) -> Text("${v.text}: $s", style = MaterialTheme.typography.bodySmall) }
                }
            }
        },
        confirmButton = {
            val v = r.workingVersion
            if (v != null) TextButton(onClick = { onApply(v.text); onDismiss() }) { Text("${v.text} übernehmen") }
            else TextButton(onClick = onDismiss) { Text("OK") }
        },
        dismissButton = { if (r.workingVersion != null) TextButton(onClick = onDismiss) { Text("Schließen") } },
    )
}

@Composable
private fun WhiteControls(lamp: Lamp, st: BulbState, c: LampController) {
    SectionLabel("Helligkeit", "${(st.brightness * 100).roundToInt()} %")
    GradientSlider(
        value = st.brightness,
        brush = Brush.horizontalGradient(listOf(Color(0xFF2B2B2B), Color(0xFFFFF4D6))),
        onChange = { c.white(it, st.warmth) },
    )
    if (st.hasTemperature) {
        val kelvin = Kelvin.fromWarmth(st.warmth, lamp.kelvinMin, lamp.kelvinMax)
        SectionLabel("Farbtemperatur", "$kelvin K")
        GradientSlider(
            value = st.warmth,
            brush = Brush.horizontalGradient(listOf(kelvinColor(lamp.kelvinMin), kelvinColor((lamp.kelvinMin + lamp.kelvinMax) / 2), kelvinColor(lamp.kelvinMax))),
            onChange = { c.white(st.brightness, it) },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
            listOf(2700, 3000, 4000, 5000, 6500).filter { it in lamp.kelvinMin..lamp.kelvinMax }.forEach { k ->
                AssistChip(onClick = { c.white(st.brightness, Kelvin.toWarmth(k, lamp.kelvinMin, lamp.kelvinMax)) }, label = { Text("$k K") })
            }
        }
        Text(
            "Die Lampe kennt nur eine relative Skala (warm … kalt). Die Kelvin-Angabe beruht auf dem in den " +
                "Lampeneinstellungen hinterlegten Bereich (${lamp.kelvinMin}–${lamp.kelvinMax} K).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ColourControls(st: BulbState, c: LampController) {
    SectionLabel("Farbton", "${st.hue.roundToInt()}°")
    GradientSlider(
        value = st.hue / 360f,
        brush = Brush.horizontalGradient((0..6).map { val (r, g, b) = BulbCodec.hsvToRgb(it * 60f, 1f, 1f); Color(r, g, b) }),
        onChange = { c.colour(it * 360f, st.saturation, st.value) },
    )
    val (r, g, b) = BulbCodec.hsvToRgb(st.hue, 1f, 1f)
    SectionLabel("Sättigung", "${(st.saturation * 100).roundToInt()} %")
    GradientSlider(
        value = st.saturation,
        brush = Brush.horizontalGradient(listOf(Color.White, Color(r, g, b))),
        onChange = { c.colour(st.hue, it, st.value) },
    )
    SectionLabel("Helligkeit", "${(st.value * 100).roundToInt()} %")
    GradientSlider(
        value = st.value,
        brush = Brush.horizontalGradient(listOf(Color.Black, Color(r, g, b))),
        onChange = { c.colour(st.hue, st.saturation, it) },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        listOf(0f, 30f, 55f, 120f, 180f, 220f, 275f, 320f).forEach { h ->
            val (pr, pg, pb) = BulbCodec.hsvToRgb(h, 1f, 1f)
            Box(
                Modifier.size(32.dp).clip(CircleShape).background(Color(pr, pg, pb))
                    .clickable { c.colour(h, 1f, st.value) },
            )
        }
    }
}

@Composable
private fun SectionLabel(title: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Normal)
    }
}

/** Schieberegler, dessen Spur einen Farbverlauf zeigt. */
@Composable
private fun GradientSlider(value: Float, brush: Brush, onChange: (Float) -> Unit) {
    Box(contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp).height(14.dp)
                .clip(RoundedCornerShape(7.dp)).background(brush),
        )
        Slider(
            value = value.coerceIn(0f, 1f),
            onValueChange = onChange,
            colors = SliderDefaults.colors(
                activeTrackColor = Color.Transparent,
                inactiveTrackColor = Color.Transparent,
                activeTickColor = Color.Transparent,
                inactiveTickColor = Color.Transparent,
            ),
        )
    }
}

// ------------------------------------------------------------------------------------ Dialoge

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditDialog(
    initial: Lamp,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (Lamp) -> Unit,
    onDelete: () -> Unit,
) {
    var name by remember { mutableStateOf(initial.name) }
    var id by remember { mutableStateOf(initial.id) }
    var key by remember { mutableStateOf(initial.localKey) }
    var ip by remember { mutableStateOf(initial.ip) }
    var version by remember { mutableStateOf(initial.version) }
    var kMin by remember { mutableStateOf(initial.kelvinMin.toString()) }
    var kMax by remember { mutableStateOf(initial.kelvinMax.toString()) }
    var confirmDelete by remember { mutableStateOf(false) }

    val keyOk = key.toByteArray().size == 16
    val kMinI = kMin.toIntOrNull(); val kMaxI = kMax.toIntOrNull()
    val kelvinOk = kMinI != null && kMaxI != null && kMinI in 1000..10000 && kMaxI in 1000..10000 && kMinI < kMaxI
    val valid = id.isNotBlank() && keyOk && kelvinOk

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "Lampe hinzufügen" else "Lampe bearbeiten") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(id, { id = it.trim() }, label = { Text("Geräte-ID") }, singleLine = true)
                OutlinedTextField(
                    key, { key = it.trim() }, label = { Text("Local Key (16 Zeichen)") }, singleLine = true,
                    isError = key.isNotEmpty() && !keyOk,
                    supportingText = { Text("${key.length}/16") },
                )
                OutlinedTextField(
                    ip, { ip = it.trim() }, label = { Text("IP-Adresse (leer = per Suche finden)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                Text("Protokollversion", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("3.1", "3.3", "3.4", "3.5").forEach { v ->
                        FilterChip(selected = version == v, onClick = { version = v }, label = { Text(v) })
                    }
                }
                Text("Kelvin-Bereich der Lampe (laut Verpackung)", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(kMin, { kMin = it }, label = { Text("warm") }, singleLine = true, isError = !kelvinOk,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                    OutlinedTextField(kMax, { kMax = it }, label = { Text("kalt") }, singleLine = true, isError = !kelvinOk,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                }
                if (!isNew) {
                    TextButton(onClick = { confirmDelete = true }) {
                        Text("Lampe entfernen", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                onSave(Lamp(id, name.ifBlank { id }, key, ip, version, kMinI!!, kMaxI!!))
            }) { Text("Speichern") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("„${initial.name}“ entfernen?") },
            text = { Text("Die Lampe wird nur aus dieser App entfernt, nicht zurückgesetzt.") },
            confirmButton = { TextButton(onClick = onDelete) { Text("Entfernen") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Abbrechen") } },
        )
    }
}

@Composable
private fun HelpDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Info, null) },
        title = { Text("Local Key besorgen") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Jede Lampe verschlüsselt ihre Befehle mit einem eigenen „Local Key“. Den kennt nur die Tuya-Cloud – " +
                        "man muss ihn also einmalig von dort abholen. Danach braucht diese App die Cloud nie wieder.",
                )
                Text("Einfachster Weg: ⋮ → „Schlüssel aus Tuya-Cloud holen“ – die App führt Schritt für Schritt durch.")
                Text("Alternativ am PC: pip install tinytuya, dann python -m tinytuya wizard – die erzeugte devices.json " +
                    "über ⋮ → „devices.json importieren“ laden.")
                Text("Oder von Hand: + antippen und Geräte-ID und Local Key eintragen.")
                Text(
                    "Wichtig: Wird eine Lampe in der Tuya-App neu gekoppelt, ändert sich ihr Local Key. " +
                        "Danach kannst du die Tuya-App deinstallieren und den Lampen im Router den Internetzugang sperren.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
    )
}
