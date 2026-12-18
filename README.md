# Android-Apps

Dieses Repository enthält zwei voneinander unabhängige Apps. Beide werden vom selben
GitHub-Actions-Workflow gebaut (*Actions → letzter Lauf → Artifacts*):

* **Part-Icipation** (`app/`, früher „Gesprächsanteil“): siehe unten
* **Licht lokal** (`licht/`): Tuya-WLAN-Lampen ohne Cloud steuern, siehe [licht/README.md](licht/README.md)

# Part-Icipation – Android-App (Gesprächsanteil)

Hört bei einem Gespräch zu, erkennt, **wer** gerade spricht, und zeigt den
**Redeanteil jeder Person in Prozent** an. Alles läuft offline auf dem Gerät;
Audio wird nur im Arbeitsspeicher verarbeitet und nie gespeichert.

## So funktioniert es

```
Mikrofon (16 kHz) ─► Silero VAD ─► Sprachabschnitte (≤ 4 s)
                                        │
                                        ▼
                          CAM++ Sprecher-Embedding (192-dim.)
                                        │
                                        ▼
                Online-Clustering (Kosinus-Ähnlichkeit zu Personen-Zentroiden)
                                        │
                                        ▼
                    Redezeit pro Person ─► Anteil in %
```

1. **Sprachaktivitätserkennung (VAD):** Silero VAD trennt Sprache von Stille/Geräuschen.
   Lange Beiträge werden nach 4 s geteilt, damit Sprecherwechsel ohne Pause erfasst werden.
2. **Sprecher-Embedding:** Jeder Abschnitt wird mit dem neuronalen Modell CAM++
   (3D-Speaker, trainiert auf VoxCeleb) in einen „Stimmabdruck“-Vektor umgerechnet.
3. **Zuordnung:** Der Vektor wird mit den bisher erkannten Personen verglichen
   (Kosinus-Ähnlichkeit). Liegt er unter der Schwelle, entsteht eine neue Person.
   Sehr ähnlich gewordene Personen werden nachträglich zusammengeführt.
4. **Anteil:** Redezeit einer Person ÷ gesamte Redezeit (Pausen zählen nicht mit).

Laufzeit-Bibliothek: [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (Apache-2.0).

## Bauen

**Variante A – Android Studio:** Ordner öffnen, Gerät anschließen, ▶ Run.
Beim ersten Gradle-Sync werden sherpa-onnx (~56 MB) und die Modelle (~30 MB)
automatisch von GitHub geladen.

**Variante B – ohne Android Studio (GitHub Actions):** Ordner in ein GitHub-Repository
pushen. Der Workflow `.github/workflows/build.yml` baut die APK und stellt sie unter
*Actions → letzter Lauf → Artifacts* zum Download bereit.

**Variante C – Kommandozeile** (Android SDK installiert, `ANDROID_HOME` gesetzt):
```
./gradlew assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
```

Mindestversion: Android 8.0 (API 26). Unterstützte Architekturen: arm64-v8a (Handys) und x86_64 (Emulator).

## Bedienung

* **Start** – fragt einmalig nach Mikrofon- und Benachrichtigungsrecht. Zuhören läuft
  als Vordergrunddienst weiter, auch bei ausgeschaltetem Bildschirm.
* **Person antippen** – umbenennen (z. B. „Anna“).
* **Einstellungen** (bei gestopptem Zuhören):
  * *Anzahl Personen* – wenn bekannt, unbedingt setzen; das macht die Zuordnung deutlich robuster.
  * *Ähnlichkeitsschwelle* – werden zu viele Personen erkannt → senken; werden
    verschiedene Personen zusammengelegt → erhöhen.

## Grenzen

* Gleichzeitiges Sprechen (Überlappung) wird nur einer Person zugerechnet.
* Sehr kurze Einwürfe (< 1 s) können keine neue Person anlegen und werden der
  ähnlichsten bekannten Person zugeschlagen.
* Ähnliche Stimmen, große Entfernung zum Handy oder viel Hall verschlechtern die Trennung.
* Die Zuordnung erfolgt erst nach Ende eines Abschnitts (≤ 4 s Verzögerung).

## Rechtlicher Hinweis

Die App speichert kein Audio. Informiere trotzdem alle Gesprächsteilnehmenden, dass
sie zuhört.
