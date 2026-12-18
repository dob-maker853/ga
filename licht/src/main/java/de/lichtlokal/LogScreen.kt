package de.lichtlokal

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Zeigt, warum Verbindungen abgebrochen sind – zur Überprüfung, ob es technische Ursachen sind. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreen(log: ConnectionLog, onBack: () -> Unit) {
    val entries by log.entries.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY) }
    val since = System.currentTimeMillis() - 30L * 24 * 3600 * 1000
    val counts = entries.filter { it.time >= since }.groupingBy { it.kind }.eachCount()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Verbindungsprotokoll") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") } },
                actions = { IconButton(onClick = { confirmClear = true }) { Icon(Icons.Filled.Delete, "Protokoll leeren") } },
            )
        },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Card {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Letzte 30 Tage", style = MaterialTheme.typography.titleMedium)
                        LogKind.entries.forEach { k ->
                            Row {
                                Text(k.title, Modifier.weight(1f))
                                Text("${counts[k] ?: 0}")
                            }
                        }
                    }
                }
            }
            item {
                Text(
                    "So liest du das: IP-Wechsel kommen vom Router (DHCP), Versionswechsel von Firmware-Updates, " +
                        "„Nicht erreichbar“ und „Wieder erreichbar“ von Stromausfall, Neustart oder WLAN-Störung der Lampe. " +
                        "„Kurz Internet freigegeben“ zeigt jeden Moment, in dem eine Lampe über die FRITZ!Box Kontakt " +
                        "zur Tuya-Cloud haben konnte, und wie lange. " +
                        "Die App behebt all das selbst. Nur „Local Key passt nicht mehr“ lässt sich lokal nicht beheben: " +
                        "Ein neuer Schlüssel entsteht nach heutigem Kenntnisstand nur beim Neukoppeln über die Tuya-Cloud. " +
                        "Taucht das auf, ohne dass du eine Lampe neu gekoppelt hast, ist das ein echter Hinweis auf einen Eingriff von außen.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (entries.isEmpty()) item { Text("Noch keine Einträge – bisher lief alles stabil.") }
            items(entries) { e ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(fmt.format(Date(e.time)), style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(88.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${e.lamp}: ${e.kind.title}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = when (e.kind) {
                                LogKind.KEY_MISMATCH, LogKind.ACCESS_FAILED -> MaterialTheme.colorScheme.error
                                LogKind.INTERNET_ACCESS, LogKind.ACCESS_REBLOCKED -> MaterialTheme.colorScheme.tertiary
                                LogKind.RECOVERED -> Color(0xFF2E7D32)
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                        )
                        Text(e.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Protokoll leeren?") },
            confirmButton = { TextButton(onClick = { log.clear(); confirmClear = false }) { Text("Leeren") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Abbrechen") } },
        )
    }
}
