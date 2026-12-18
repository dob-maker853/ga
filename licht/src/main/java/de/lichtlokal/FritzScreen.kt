package de.lichtlokal

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import de.lichtlokal.tuya.FritzBoxHostFilter

/**
 * Einrichtung der kurzen Internetfreigabe über die FRITZ!Box: Die Lampen bleiben gesperrt; nur wenn eine
 * bestimmte Lampe bedient wird und lokal nicht antwortet, gibt die App genau diese kurz frei und sperrt
 * sie wieder, sobald sie antwortet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FritzScreen(vm: LightsViewModel, onBack: () -> Unit) {
    val existing = remember { vm.fritzConfig() }
    val configured by vm.fritzConfigured.collectAsState()
    var url by remember { mutableStateOf(existing?.url ?: FritzBoxHostFilter.DEFAULT_URL) }
    var user by remember { mutableStateOf(existing?.user ?: "") }
    var password by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    // Android 13+: Erlaubnis für die Benachrichtigung während des Verbindungsaufbaus
    val notifPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("FRITZ!Box-Freigabe") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Manche Lampen reagieren nach dem Einschalten erst lokal, wenn sie kurz die Tuya-Cloud erreicht haben. " +
                    "Mit diesen Angaben gibt die App einer Lampe nur dann – und nur dieser einen – kurz Internet, wenn du " +
                    "sie bedienst und sie lokal nicht antwortet. Sobald sie antwortet, wird sie sofort wieder gesperrt.",
            )
            OutlinedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Einmalig in der FRITZ!Box", style = MaterialTheme.typography.titleSmall)
                    Text("1. Heimnetz → Netzwerk → Netzwerkeinstellungen: „Zugriff für Anwendungen zulassen“ einschalten.")
                    Text("2. System → FRITZ!Box-Benutzer: einen eigenen Benutzer für diese App anlegen, Recht „FRITZ!Box Einstellungen“.")
                    Text("3. Hier eintragen und speichern, dann „Alle Lampen jetzt sperren“.")
                    Text("4. Internet → Filter → Kindersicherung: bei den Lampen das Zugangsprofil „Standard“ wählen. " +
                        "Gesperrt sind sie dann über die gerätebezogene Sperre, die die App steuern kann.")
                }
            }
            OutlinedTextField(url, { url = it.trim() }, label = { Text("Adresse") }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(user, { user = it.trim() }, label = { Text("Benutzername") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                password, { password = it }, label = { Text(if (existing != null) "Kennwort (leer = unverändert)" else "Kennwort") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = user.isNotBlank() && (password.isNotEmpty() || existing != null),
                    onClick = {
                        vm.saveFritz(url, user, password.ifEmpty { existing?.password ?: "" })
                        if (android.os.Build.VERSION.SDK_INT >= 33) {
                            notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        }
                        password = ""
                        result = "Gespeichert. Das Kennwort liegt verschlüsselt auf diesem Handy."
                    },
                ) { Text("Speichern") }
                if (configured) OutlinedButton(onClick = { vm.clearFritz(); result = "Zugangsdaten gelöscht." }) { Text("Löschen") }
            }
            if (configured) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !busy, onClick = { busy = true; vm.testFritz { result = it; busy = false } }) {
                        Text("Verbindung testen")
                    }
                    OutlinedButton(enabled = !busy, onClick = { busy = true; vm.blockAllLamps { result = it; busy = false } }) {
                        Text("Alle Lampen jetzt sperren")
                    }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            result?.let { Card { Text(it, Modifier.padding(12.dp)) } }
            Text(
                "Die App spricht die FRITZ!Box nur im Heimnetz an (Schnittstelle TR-064). Zugangsdaten verlassen das Handy nicht.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
