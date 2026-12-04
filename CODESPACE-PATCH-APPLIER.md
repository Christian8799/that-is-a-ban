# Patch im Codespace anwenden

1. Öffne den Codespace über den Link im Pull Request bzw. über **Code → Codespaces**.
2. Lade deine `.patch`-Datei im VS-Code-Explorer in den obersten Repository-Ordner hoch (Rechtsklick auf den Ordner → **Upload...**).
3. Öffne **Terminal → New Terminal**.
4. Führe aus:

   ```bash
   ./scripts/apply-uploaded-patch.sh
   ```

   Wenn mehrere Patch-Dateien vorhanden sind, gib den Namen explizit an:

   ```bash
   ./scripts/apply-uploaded-patch.sh ./that-is-a-ban_grimac-honeypot.patch
   ```

Das Skript erstellt einen neuen Branch, prüft und wendet den Patch mit Git an, erstellt einen Commit, pusht ausschließlich diesen Branch und öffnet einen Pull Request gegen `main`. Es schreibt niemals direkt auf `main`.

Wenn Git einen Konflikt meldet, wird kein Commit/PR erstellt. Dann bitte die Konflikte im Codespace prüfen und nicht blind überschreiben.
