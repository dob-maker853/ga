package de.lichtlokal

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.lichtlokal.tuya.TuyaRegion

/**
 * Geführte Einrichtung: holt die Local Keys einmalig aus der Tuya-Cloud – ganz ohne PC.
 * Die Anleitung folgt der tinytuya-README (Abschnitt „Setup Wizard“).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudImportScreen(vm: LightsViewModel, onBack: () -> Unit) {
    val busy by vm.cloudBusy.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val uri = LocalUriHandler.current
    var accessId by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var showSecret by remember { mutableStateOf(false) }
    var region by remember { mutableStateOf(TuyaRegion.EU) }
    var regionMenu by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Schlüssel aus der Tuya-Cloud holen") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Deine Lampen haben ihre Schlüssel schon – die Tuya-Cloud kennt sie. Mit diesen Schritten holt die App " +
                    "sie einmalig ab. Die Lampen werden dabei nicht verändert und nicht neu gekoppelt. " +
                    "Dauer: etwa 10 Minuten. Schritte 1–3 am besten im Browser eines PCs oder Tablets – dort erscheint in Schritt 3 " +
                    "ein QR-Code, den du mit dem Handy scannst.",
            )

            Step(1, "Entwicklerkonto anlegen") {
                Text("Auf platform.tuya.com (früher iot.tuya.com) kostenlos registrieren und anmelden. " +
                    "Bei der Frage nach dem Kontotyp „Skip this step…“ wählen.")
                Text("Wichtig: Die Entwickler-Konsole gibt es nur in der Desktop-Ansicht. Im Handy-Browser leitet Tuya " +
                    "sonst auf eine Werbeseite („Product“, „App“, „Cloud Development“ …) um. Am besten am PC öffnen – " +
                    "oder in Chrome über ⋮ → „Desktopwebsite“ ankreuzen.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { uri.openUri("https://platform.tuya.com/cloud") }) { Text("platform.tuya.com öffnen") }
            }
            Step(2, "Cloud-Projekt erstellen") {
                Text("Links in der Seitenleiste „Cloud“ → „Development“ → „Create Cloud Project“. Als Data Center „Central Europe“ wählen. " +
                    "Den anschließenden Konfigurations-Assistenten überspringen.")
                Text("Unter „Service API“ müssen „IoT Core“ und „Authorization“ abonniert sein " +
                    "(„Go to Authorize“ → abonnieren; Pop-up-Blocker ausschalten).", style = MaterialTheme.typography.bodySmall)
            }
            Step(3, "Deine Tuya-App verknüpfen") {
                Text("Im Projekt: „Devices“ → „Link Tuya App Account“ → „Add App Account“ → „Automatic“ und " +
                    "„Read Only Status“ → OK. Es erscheint ein QR-Code.")
                Text("In der Tuya- bzw. Smart-Life-App: Reiter „Ich“ → Scan-Symbol oben rechts → QR-Code scannen → bestätigen. " +
                    "Danach stehen deine Lampen im Projekt unter „Devices“.")
                Text("Der QR-Code muss auf einem zweiten Bildschirm stehen (PC, Laptop, Tablet, zweites Handy, " +
                    "Smart-TV-Browser), damit die Kamera des Handys ihn erfassen kann.",
                    style = MaterialTheme.typography.bodySmall)
                Text("Nur ein Gerät? Bildschirmfoto vom QR-Code machen und prüfen, ob der Scanner der Tuya-App " +
                    "ein Bild aus der Galerie („Album“) laden kann – das bieten nicht alle Versionen.",
                    style = MaterialTheme.typography.bodySmall)
                Text("Erscheinen keine Geräte, passt das Data Center nicht – dann ein anderes probieren.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Step(4, "Zugangsdaten eintragen") {
                Text("Im Projekt unter „Overview“ stehen „Access ID/Client ID“ und „Access Secret/Client Secret“. " +
                    "Hier einfügen:")
                OutlinedTextField(
                    accessId, { accessId = it.trim() }, label = { Text("Access ID") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    secret, { secret = it.trim() }, label = { Text("Access Secret") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { TextButton(onClick = { showSecret = !showSecret }) { Text(if (showSecret) "verbergen" else "zeigen") } },
                )
                ExposedDropdownMenuBox(expanded = regionMenu, onExpandedChange = { regionMenu = it }) {
                    OutlinedTextField(
                        region.label, {}, readOnly = true, label = { Text("Data Center (wie im Projekt)") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(regionMenu) },
                        modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable),
                    )
                    ExposedDropdownMenu(expanded = regionMenu, onDismissRequest = { regionMenu = false }) {
                        TuyaRegion.entries.forEach { r ->
                            DropdownMenuItem(text = { Text(r.label) }, onClick = { region = r; regionMenu = false })
                        }
                    }
                }
                Button(
                    enabled = !busy && accessId.isNotBlank() && secret.isNotBlank(),
                    onClick = { vm.importFromCloud(accessId, secret, region, onSuccess = onBack) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Lampen abrufen")
                }
                message?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }

            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Text(
                    "Datenschutz: Nur beim Tippen auf „Lampen abrufen“ verbindet sich die App mit der Tuya-Cloud " +
                        "(${region.host}) und liest die Geräteliste. Access ID und Secret werden nicht gespeichert; das " +
                        "Secret verlässt das Handy nicht (es dient nur zum Signieren). Danach kannst du das Cloud-Projekt " +
                        "löschen. Nur wenn du eine Lampe später neu koppelst, brauchst du diesen Weg noch einmal.",
                    Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun Step(n: Int, title: String, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("$n", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.width(12.dp))
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            content()
        }
    }
}
