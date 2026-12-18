# Licht lokal – Tuya-Lampen ohne Cloud steuern

Android-App, die WLAN-Lampen auf Tuya-Basis (Tuya Smart, Smart Life und viele Marken
mit derselben Elektronik) **direkt im Heimnetz** schaltet: an/aus, Helligkeit,
Farbtemperatur in Kelvin und Farbe. Die Tuya-App und die Tuya-Cloud werden nicht
benötigt, abgesehen von einem einmaligen Schritt, um die Schlüssel der Lampen zu bekommen.

## Was die App (nicht) tut

* Sie spricht im Betrieb nur mit Adressen im eigenen WLAN: TCP-Port 6668 zur Lampe, UDP 6666/6667/7000
  für die Gerätesuche. Einzige Ausnahme ist der einmalige, ausdrücklich gestartete Abruf der Schlüssel
  (siehe unten). Keine Analyse- oder Werbebibliothek, kein Konto.
* Berechtigungen: Netzwerk, WLAN-Status und Multicast-Empfang. Keine Standort-,
  Kontakt- oder Kameraberechtigung.
* Die Local Keys liegen im app-privaten Speicher. Android-Backups sind abgeschaltet
  (`allowBackup=false`), damit sie nicht in einer Cloud-Sicherung landen.

## Einrichtung

### 1. Local Keys einmalig abholen (in der App, ohne PC)

Deine Lampen haben ihre Schlüssel schon seit dem Einrichten in der Tuya-App. Die Tuya-Cloud kennt sie,
zeigt sie aber nirgends an. Die App holt sie **einmalig** über die offizielle Entwickler-Schnittstelle ab.
Die Lampen werden dabei weder verändert noch neu gekoppelt.

In der App: **„Lampen einrichten“** (bzw. ⋮ → *Schlüssel aus Tuya-Cloud holen*). Die App führt durch
vier Schritte:

1. Auf <https://platform.tuya.com> (früher iot.tuya.com) ein kostenloses Entwicklerkonto anlegen.
   **Die Konsole funktioniert nur in der Desktop-Ansicht.** Im Handy-Browser leitet Tuya auf eine
   mobile Werbeseite um. Also am PC öffnen oder in Chrome ⋮ → „Desktopwebsite“ ankreuzen und
   <https://platform.tuya.com/cloud> aufrufen.
2. *Cloud → Development → Create Cloud Project*: ein Cloud-Projekt erstellen (Data Center „Central Europe“). Unter *Service API* müssen
   „IoT Core“ und „Authorization“ abonniert sein.
3. *Devices → Link Tuya App Account → Add App Account* und den QR-Code mit der Tuya-/Smart-Life-App
   scannen (Reiter „Ich“ → Scan-Symbol oben rechts). Dafür muss der QR-Code auf einem **zweiten Bildschirm**
   stehen (PC, Tablet, zweites Handy). Mit nur einem Gerät: Bildschirmfoto machen und prüfen, ob der Scanner
   der Tuya-App Bilder aus der Galerie laden kann. Das bieten nicht alle Versionen.
4. *Access ID* und *Access Secret* aus der Projektübersicht in die App kopieren und **„Lampen abrufen“**
   tippen. Die App findet die Lampen danach selbst im WLAN.

Die Anleitung folgt der tinytuya-README (Abschnitt *Setup Wizard*). Tuya ändert seine Oberfläche gelegentlich,
die Bezeichnungen können deshalb leicht abweichen. Die tinytuya-README wird bei solchen Änderungen meist rasch angepasst.

**Datenschutz:** Das ist die einzige Stelle, an der die App einen Server im Internet anspricht, und nur
auf Knopfdruck. Sie stellt zwei lesende Anfragen: Zugangstoken holen und Geräteliste lesen. Access ID und
Secret werden nicht gespeichert. Das Secret verlässt das Handy nicht, es dient nur zum Signieren der Anfragen.
Danach kann das Cloud-Projekt gelöscht werden. Laut tinytuya ist der kostenlose Zugang („IoT Core“) ein
Testzeitraum von einem Monat. Wird er später noch einmal gebraucht (Lampe neu gekoppelt), lässt er sich verlängern.

### 2. Alternativen

* **devices.json:** am PC `pip install tinytuya` und `python -m tinytuya wizard` ausführen, die Datei
  aufs Handy kopieren und über **⋮ → devices.json importieren** laden.
* **Von Hand:** **+** antippen und Geräte-ID und Local Key eintragen.

### 3. Optional: Cloud-Zugang der Lampen kappen

* Die Tuya-App kann danach deinstalliert werden. Wichtig: Wird eine Lampe in der Tuya-App
  **neu gekoppelt**, bekommt sie einen neuen Local Key, und der Import muss wiederholt werden.
* Für maximalen Datenschutz kann man den Lampen im Router den Internetzugang sperren
  (z. B. FRITZ!Box: *Kindersicherung → Zugangsprofil „Gesperrt“* oder ein eigenes Gast-/IoT-Netz).
  Die lokale Steuerung funktioniert weiter. Laut Erfahrungsberichten versuchen manche Lampen
  danach regelmäßig, die Cloud zu erreichen, und starten gelegentlich neu. Das ist modellabhängig.

## Bedienung

* **Liste:** Schalter je Lampe, „Alle an“ / „Alle aus“. Der Farbpunkt zeigt den aktuellen Zustand.
* **Lampe antippen:** *Weiß* mit Helligkeit und Farbtemperatur (Kelvin, mit Schnelltasten
  2700/3000/4000/5000/6500 K) oder *Farbe* mit Farbton, Sättigung und Helligkeit.
* **Stift-Symbol:** Name, Local Key, IP, Protokollversion und den **Kelvin-Bereich** der Lampe
  einstellen. Tuya-Lampen kennen nur eine relative Skala von warm (0) bis kalt (1000). Die
  Kelvin-Anzeige rechnet mit dem hier hinterlegten Bereich (Standard 2700–6500 K, steht meist
  auf der Verpackung).

## Stabile Verbindungen

Die App repariert abgebrochene Verbindungen selbst. Man muss nie „neu verbinden“ oder Lampen neu einrichten,
außer wenn sich der Local Key wirklich geändert hat.

| Ursache | Was die App tut |
|---|---|
| Lampe hat eine offene Verbindung still geschlossen (Leerlauf, Neustart) | sofort neu verbinden, unbemerkt |
| Router hat der Lampe eine neue IP gegeben (DHCP) | Lampe per UDP-Broadcast suchen, neue IP übernehmen und speichern |
| Firmware-Update hat die Protokollversion geändert (z. B. 3.3 → 3.5) | andere Versionen probieren, passende übernehmen und speichern |
| Lampe war stromlos oder hing | solange die App offen ist, automatisch neu versuchen (15 s bis 2 min Abstand) |
| andere App hält die (einzige) lokale Verbindung | wird als solche gemeldet |
| Local Key geändert (Lampe neu gekoppelt) | klar benennen: `devices.json` neu erzeugen und importieren |

**Verbindungsprotokoll** (⋮ → Verbindungsprotokoll): Hier steht dauerhaft, aber nur auf dem Handy, *warum*
eine Verbindung abgebrochen ist, mit einer Übersicht über 30 Tage. So lässt sich nachprüfen, ob Abbrüche
technische Gründe haben oder ob sich Schlüssel ändern. Nach allem, was dokumentiert ist, ändert sich der
Local Key nur beim Neukoppeln über die Tuya-Cloud (tinytuya-README, tuya-local-README), nicht nach Zeit.

**Empfehlung:** Im Router für jede Lampe eine feste IP-Adresse reservieren (FRITZ!Box: *Heimnetz →
Netzwerk → Gerät bearbeiten → „Diesem Netzwerkgerät immer die gleiche IPv4-Adresse zuweisen“*).
Das beseitigt die häufigste Ursache überhaupt.

## Kurze Internetfreigabe über die FRITZ!Box (optional)

Manche Lampen reagieren nach dem Einschalten ohne Internet lokal erst, wenn sie kurz die Tuya-Cloud
erreicht haben. Ist die FRITZ!Box eingerichtet (⋮ → *FRITZ!Box-Freigabe*), gilt:

* Alle Lampen bleiben **gesperrt**. Die App gibt nie mehrere Lampen gleichzeitig frei; weitere warten,
  bis die laufende Freigabe beendet ist.
* Freigegeben wird nur eine Adresse, unter der sich nachweislich *diese* Lampe befindet (gespeicherte
  Adresse oder Meldung der Lampe mit ihrer ID), und nur, wenn Internet überhaupt helfen kann – nicht bei
  falschem Schlüssel, falschem Gerät oder stromloser Lampe.
* Nur wenn du **eine bestimmte Lampe bedienst** und **genau diese** lokal nicht antwortet, gibt die App
  **nur sie** frei. Bei Lampen ohne bekannten Zustand tippst du dafür auf „Verbinden“.
* **Sobald die Lampe lokal antwortet, wird sie sofort wieder gesperrt.** Erst danach führt die App den
  Befehl aus, lokal und ohne Internet.
* Antwortet sie nach 5 Minuten noch nicht, wird sie ebenfalls wieder gesperrt. Die Freigabe kann bei der
  FRITZ!Box einige Sekunden bis Minuten dauern.
* Der Verbindungsaufbau läuft auch weiter, wenn du die App verlässt oder den Bildschirm ausschaltest.
  Währenddessen zeigt Android eine Benachrichtigung („… wird verbunden“). Sie verschwindet, sobald die
  Lampe wieder gesperrt ist.
* Absicherung: Beim Verlassen der App sperrt sie jede Freigabe, die nicht gerade aufgebaut wird. Beim
  nächsten Start sperrt sie jede, die offen geblieben ist, z. B. nach einem Absturz.

Einrichtung (einmalig):
1. FRITZ!Box: *Heimnetz → Netzwerk → Netzwerkeinstellungen → „Zugriff für Anwendungen zulassen“*.
2. *System → FRITZ!Box-Benutzer*: eigenen Benutzer anlegen, Recht „FRITZ!Box Einstellungen“.
3. In der App eintragen, speichern, dann „Alle Lampen jetzt sperren“.
4. *Internet → Filter → Kindersicherung*: bei den Lampen das Zugangsprofil **„Standard“** wählen. Ein
   Profil „gesperrt“ kann die App nicht aufheben. Die Sperre übernimmt dann die gerätebezogene Sperre,
   die die App steuert. „Verbindung testen“ zeigt für jede Lampe, ob das stimmt.

Technik: FRITZ!Box-Schnittstelle TR-064, Dienst `X_AVM-DE_HostFilter` (`DisallowWANAccessByIP`,
`GetWANAccessByIP`), [AVM-Spezifikation](https://fritz.com/fileadmin/user_upload/Global/Service/Schnittstellen/x_hostfilterSCPD.pdf).
Das Kennwort liegt verschlüsselt im Android-Schlüsselspeicher.

## Fehlersuche

| Meldung | Ursache / Abhilfe |
|---|---|
| *Keine Antwort …* | Lampe hängt oder WLAN gestört. Die App versucht es automatisch weiter |
| *Verbindung abgelehnt …* | Viele Tuya-Lampen erlauben nur **eine** lokale Verbindung gleichzeitig. Tuya-App oder Home Assistant trennen |
| *… akzeptiert den Local Key nicht mehr* | Lampe wurde neu gekoppelt: `devices.json` neu erzeugen und importieren (überschreibt nur die Schlüssel) |
| *Lampe ist im WLAN, nimmt aber keine Verbindung an* / Verbindungsprüfung: „keine Antwort“ bei allen Versionen | Andere App verbunden, **oder** frisch gekoppelte Lampe braucht einmal Cloud-Kontakt: in der FRITZ!Box die Sperre für diese Lampe ein paar Minuten aufheben, Lampe aus- und einschalten, wieder sperren. Danach läuft sie auch gesperrt (beobachtet, Ursache nicht dokumentiert). Neue Lampen nach dem Koppeln am besten einige Minuten online lassen, bevor man sie sperrt. |
| Lampe zeigt „Aus – ohne Strom“ | Lampe ist am Lichtschalter aus oder nicht im WLAN. Nach dem Einschalten verbindet sich die App innerhalb von etwa 30 s von selbst. |
| Suche findet nichts | Handy und Lampen müssen im selben Netz sein; manche Router oder Gastnetze blockieren Broadcasts. IP dann von Hand eintragen |

## Version

Die Versionsnummer steht unten in der Lampenliste, z. B. „1.0.63 (7fa70b6)“. Die letzte Zahl ist die
fortlaufende Build-Nummer von GitHub Actions, in Klammern der Code-Stand (Commit).

## Aufbau

```
tuya/   reine Kotlin-Bibliothek (ohne Android) – lokales Tuya-Protokoll
        TuyaCrypto   AES-ECB/GCM, HMAC-SHA256, CRC32
        TuyaFrame    Rahmenformate 0x55AA (3.1–3.4) und 0x6699 (3.5)
        TuyaClient   TCP-Verbindung, Sitzungsschlüssel (3.4/3.5), Status lesen/setzen
        Bulb         Datenpunkte der Lampen (Typ A/B/C), Farb-/Kelvin-Umrechnung
        Discovery    UDP-Broadcasts der Geräte, Import von devices.json
        TuyaCloudImport  einmaliger Abruf der Local Keys (Tuya-OpenAPI, signiert wie tinytuya)
        ResilientConnection  Selbstheilung: tote Verbindung, neue IP, neue Version, Schlüsselprüfung
licht/  Android-App (Jetpack Compose)
```

Unterstützt werden die Protokollversionen **3.1, 3.3, 3.4 und 3.5**. 3.1 nutzen ältere Lampen
(oft erkennbar an 20-stelligen, mit Ziffern beginnenden Geräte-IDs).

Die Protokolldetails folgen der Referenzimplementierung tinytuya. Die Tests (`./gradlew :tuya:test`)
prüfen die Bibliothek gegen Testvektoren, die mit tinytuya 1.22.0 erzeugt wurden, und gegen eine
simulierte Lampe für alle drei Versionen. Zusätzlich wurde geprüft, dass der tinytuya-Client
die simulierte Lampe ebenfalls korrekt steuert.

## Quellen

* J. Cox u. a.: *tinytuya – Python module to interface with Tuya WiFi smart devices*,
  <https://github.com/jasonacox/tinytuya> (Protokoll, Datenpunkte, Setup-Wizard)
* make-all: *tuya-local* (Home-Assistant-Integration), Hinweise zu Schlüsselwechsel beim Koppeln und
  zur Beschränkung auf eine lokale Verbindung, <https://github.com/make-all/tuya-local>
* J. Ren, D. J. Dubois, D. Choffnes, A. M. Mandalari, R. Kolcun, H. Haddadi:
  *Information Exposure From Consumer IoT Devices: A Multidimensional, Network-Informed
  Measurement Approach.* ACM Internet Measurement Conference (IMC) 2019,
  <https://moniotrlab.khoury.northeastern.edu/publications/imc19/>
* *Communication challenges of the Tuya Smart platform in a smart home* (Verkehrsanalyse
  u. a. einer Tuya-Lampe), ERK 2023, <https://erk.fe.uni-lj.si/2023/papers/stern(komunikacijski_izzivi).pdf>
