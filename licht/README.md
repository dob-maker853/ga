# Licht lokal – Tuya-Lampen ohne Cloud steuern

Android-App, die WLAN-Lampen auf Tuya-Basis (Tuya Smart, Smart Life und viele Marken
mit derselben Elektronik) **direkt im Heimnetz** schaltet: an/aus, Helligkeit,
Farbtemperatur in Kelvin und Farbe. Die Tuya-App und die Tuya-Cloud werden nicht
benötigt, abgesehen von einem einmaligen Schritt, um die Schlüssel der Lampen zu bekommen.

## Was die App (nicht) tut

* Sie spricht nur mit Adressen im eigenen WLAN: TCP-Port 6668 zur Lampe, UDP 6666/6667/7000
  für die Gerätesuche. Der Code enthält keine Server-Adresse, keine Analyse- oder
  Werbebibliothek und kein Konto.
* Berechtigungen: Netzwerk, WLAN-Status und Multicast-Empfang. Keine Standort-,
  Kontakt- oder Kameraberechtigung.
* Die Local Keys liegen im app-privaten Speicher. Android-Backups sind abgeschaltet
  (`allowBackup=false`), damit sie nicht in einer Cloud-Sicherung landen.

## Einrichtung

### 1. Local Keys einmalig besorgen

Jede Lampe verschlüsselt ihre Befehle mit einem eigenen 16-stelligen *Local Key*. Den
vergibt die Tuya-Cloud beim Koppeln. Man muss ihn deshalb **einmal** dort abholen.
Am einfachsten geht das mit dem quelloffenen Python-Werkzeug
[tinytuya](https://github.com/jasonacox/tinytuya):

1. Auf <https://iot.tuya.com> ein kostenloses Entwicklerkonto anlegen und ein Cloud-Projekt
   erstellen (Rechenzentrum „Central Europe“).
2. Unter *Devices → Link App Account* das Konto der Tuya-/Smart-Life-App per QR-Code verknüpfen.
3. Am PC: `pip install tinytuya`, dann `python -m tinytuya wizard`. Den Fragen folgen
   (API-Key und Secret stehen in der Projektübersicht). Das Ergebnis ist eine `devices.json`
   mit Name, ID, Local Key und meist auch IP und Protokollversion jeder Lampe.

Die genaue, aktuelle Anleitung steht in der tinytuya-README (Abschnitt *Setup Wizard*).

### 2. In die App übernehmen

`devices.json` aufs Handy kopieren, dann in der App **⋮ → devices.json importieren**.
Lampen werden übernommen, andere Gerätearten wie Steckdosen übersprungen.
Danach sucht die App die Lampen automatisch im WLAN (Lupe oben) und ergänzt IP-Adresse
und Protokollversion.

Alternativ lassen sich Lampen über **+** von Hand eintragen.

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

## Fehlersuche

| Meldung | Ursache / Abhilfe |
|---|---|
| *Keine Antwort …* | Lampe hängt oder WLAN gestört. Die App versucht es automatisch weiter |
| *Verbindung abgelehnt …* | Viele Tuya-Lampen erlauben nur **eine** lokale Verbindung gleichzeitig. Tuya-App oder Home Assistant trennen |
| *… akzeptiert den Local Key nicht mehr* | Lampe wurde neu gekoppelt: `devices.json` neu erzeugen und importieren (überschreibt nur die Schlüssel) |
| Suche findet nichts | Handy und Lampen müssen im selben Netz sein; manche Router oder Gastnetze blockieren Broadcasts. IP dann von Hand eintragen |

## Aufbau

```
tuya/   reine Kotlin-Bibliothek (ohne Android) – lokales Tuya-Protokoll
        TuyaCrypto   AES-ECB/GCM, HMAC-SHA256, CRC32
        TuyaFrame    Rahmenformate 0x55AA (3.1–3.4) und 0x6699 (3.5)
        TuyaClient   TCP-Verbindung, Sitzungsschlüssel (3.4/3.5), Status lesen/setzen
        Bulb         Datenpunkte der Lampen (Typ A/B/C), Farb-/Kelvin-Umrechnung
        Discovery    UDP-Broadcasts der Geräte, Import von devices.json
        ResilientConnection  Selbstheilung: tote Verbindung, neue IP, neue Version, Schlüsselprüfung
licht/  Android-App (Jetpack Compose)
```

Unterstützt werden die Protokollversionen **3.3, 3.4 und 3.5**, also praktisch alle Lampen
der letzten Jahre. Das sehr alte Protokoll 3.1 fehlt.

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
