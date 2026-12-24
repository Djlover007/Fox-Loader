# Fox Loader

Videos, GIFs, Bilder und Ton aufs Handy speichern, wie ssstwitter, nur als eigene App: **X, TikTok, Instagram, Facebook, Reddit, YouTube** und andere Seiten. Design by Mr.Fox.

1. **Link holen:** in der App auf *Teilen* tippen und **Fox Loader** wählen, oder den Link kopieren
2. **Qualität wählen:** 1080p, 720p, 360p … (beste ist vorausgewählt)
3. **Speichern:** Videos landen in der Galerie unter „Movies/Fox Loader“, Bilder unter „Pictures/Fox Loader“

Zusätzlich:
- **Teilen an Fox Loader** speichert sofort (abschaltbar)
- **Kopierter Link** wird beim Öffnen automatisch erkannt
- mehrere Videos/Bilder in einem Post, „Alle laden“
- TikTok ohne Wasserzeichen, auch Foto-Slides und „Nur Ton“
- Instagram Reels, Beiträge, Karussells, Storys (Anmeldung in der App für Storys/private Konten)
- Facebook-Videos, Reddit-Videos mit Ton, Galerien
- YouTube bis 1080p, Bild und Ton werden auf dem Handy zusammengefügt; „Nur Ton“ als MP3 (192 kbit/s, auf dem Handy umgewandelt) oder M4A
- XNXX und XVideos bis 1080p (Stream-Stücke werden zu einer MP4 zusammengesetzt)
- **Browser in der App:** Seitennamen antippen (X, TikTok, XNXX …) oder eigene Seite öffnen, normal suchen und stöbern, beim Video oben „↓ Laden“, mit Werbeblocker (eingebaute Liste + StevenBlack-Liste)
- andere Seiten: Fox Loader sucht MP4-Videos auf der Seite
- Kurzlinks (t.co, vm.tiktok.com, fb.watch, redd.it, youtu.be)
- **Telegram:** öffentliche Kanäle ohne Anmeldung; mit Telegram-Anmeldung (QR-Code) auch eigene private Kanäle, Gruppen und Chats. Gesperrte Chats („Speichern beschränken“) bleiben gesperrt.
- **Profile (X und Instagram):** Link zu einem Profil einfügen (x.com/name oder instagram.com/name), alle Videos als Raster sehen, auswählen und viele auf einmal laden (Anmeldung in der App nötig)
- **Vorschau:** Videos vor dem Laden in der App ansehen, nach oben wischen = nächstes Video (auch YouTube/Reddit mit Ton), direkt aus der Vorschau laden
- **Schon geladen:** Profile zeigen Häkchen an allem, was du schon hast (auch nach Neustart), dazu „Nur neue“
- **Favoriten beobachten (Glocke):** Meldung bei neuen Videos, auf Wunsch gleich laden; Android prüft auch, wenn die App zu ist (X, öffentliche Telegram-Kanäle), Windows neben der Uhr
- **Reiter „Profile“:** Favoriten (Stern), zuletzt angesehen, „Folge ich“ von X und Instagram, Telegram-Chats – antippen und die Videos sehen
- beim Neustart wird das zuletzt Angesehene wieder geöffnet
- Liste „Meine Downloads“: abspielen, teilen, Post öffnen, löschen

Die Daten kommen direkt von den Seiten; als Ersatz FxTwitter, vxTwitter und TikWM. Keine Werbung. YouTube und Instagram ändern ihre Schnittstellen öfter, dann hilft ein App-Update.

## Windows-App
Dieselbe Oberfläche gibt es auch für Windows 10/11: **`FoxLoader-Setup.exe`** im neuesten Release. Alles wie auf dem Handy, dazu:
- eigener **Fox-Browser** mit Tabs, Adresszeile, Lesezeichen, Werbeblocker und Video-Erkennung (auch in eingebetteten Seiten)
- **Vorschau** mit Tastatur und Mausrad (Pfeil runter = nächstes Video)
- Links und .torrent-Dateien ins Fenster ziehen, Strg+V überall
- läuft neben der Uhr weiter, Fortschritt in der Taskleiste, Meldung wenn fertig
- **Speicherort** frei wählbar; Standard sind „Fox Loader“-Ordner in Videos, Musik, Bilder und Downloads
- Videos, Streams und MP3 (mit Titel und Cover) verarbeitet das mitgelieferte [ffmpeg](https://ffmpeg.org) (GPL, Lizenz liegt im Programmordner)

Beim ersten Start warnt Windows, weil der Installer nicht signiert ist: „Weitere Informationen“ → „Trotzdem ausführen“.

Die APK und den Windows-Installer baut GitHub Actions bei jedem Push auf `main` und hängt sie an ein Release. Updates kommen danach direkt über die App.

Nur für den privaten Gebrauch: Videos anderer nicht als eigene wieder hochladen.

## Download-Manager (wie 1DM)
- **Jede Datei laden**: ZIP, APK, PDF, ISO, MKV … über „+ Datei laden“, Teilen oder den Browser
- **Turbo**: eine Datei in bis zu 16 Teilen gleichzeitig (wenn der Server mitmacht)
- **Pause / Fortsetzen**, auch nach Neustart oder Verbindungsabbruch
- **Abgelaufene Links**: bricht ein Download mit 403 ab, holt Fox Loader selbst eine frische Adresse und lädt an derselben Stelle weiter
- **Streams mit getrenntem Ton** (HLS mit eigener Tonspur, Byte-Bereiche) werden komplett zusammengesetzt
- **Warteschlange** (1–5 gleichzeitig), **Nur WLAN**, Fortschritt mit Tempo und Restzeit
- **Hintergrund**: läuft mit Benachrichtigung weiter, „Alle pausieren“, Meldung wenn fertig
- **Browser**: Datei-Downloads der Seite werden übernommen, 🎬-Knopf zeigt erkannte Videos/Streams, lange drücken auf Links/Bilder
- **Eingebettete Player** (z. B. Bunny.net Stream auf Kurs- und Verkaufsseiten) werden erkannt, mit Titel und allen Qualitäten; Seiten, die sich erst mit JavaScript aufbauen, öffnet Fox Loader unsichtbar und sucht dort weiter
- **Torrents**: Magnet-Links (Browser, Teilen, Einfügen) und .torrent-Dateien; Dateien einzeln auswählen, Pause/Fortsetzen, Quellen und Tempo; fertige Dateien landen im Download-Ordner bzw. in der Galerie

## Signierschlüssel
Der alte Schlüssel lag offen im Repo. `signing/fox-sign.sh` signiert die APK zusätzlich mit einem neuen, geheimen Schlüssel aus dem GitHub-Secret `FOX_SIGN` (Schlüsselwechsel mit Lineage: Updates klappen ohne Neuinstallation, ältere Handys unter Android 9 prüfen weiter den alten). Ohne Secret läuft nur ein Probelauf.
