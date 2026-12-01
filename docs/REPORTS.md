# Player reports and replay clips

That'sABan embeds the MIT-licensed FlashbackServer recording engine. **No separate FlashbackServer plugin is required.** The embedded engine includes separate NMS adapters for Paper 1.21.11 and Paper 26.3.

The server creates native Flashback `.flashback` replay files. These are not MP4 videos or ReplayMod `.mcpr` files. Staff can open them with the [Flashback client mod](https://modrinth.com/mod/flashback).

## Requirements

- Paper 1.21.11 with Java 21, or Paper 26.3 with Java 25.
- That'sABan with `reports.enabled: true`.
- Staff client with both the [Flashback mod](https://modrinth.com/mod/flashback) and the [That'sABan Replay Viewer](https://github.com/Christian8799/ThatsABan-ReplayViewer) Fabric mod installed.
- Optional [ViaVersion](https://viaversion.com/) server plugin when staff need to open a replay on a different Minecraft protocol version. ViaVersion must support both the recorded server version and the staff client's version (for Minecraft 26.3, use a ViaVersion release that supports protocol 777).

Replay capture is available on Paper 1.21.11 and Paper 26.3. Each version uses its own NMS adapter. Other server versions fail closed for replay capture instead of using an incompatible adapter.

## Rolling evidence buffer

That'sABan arms a rolling buffer for each online player after join. It records outgoing gameplay packets in memory and periodically creates a fresh world-state keyframe. When a report is submitted, the buffer is saved to a report-specific `.flashback` file.

Default configuration:

```yaml
reports:
  enabled: true
  cooldown-seconds: 60
  max-reason-length: 200
  clip-window-seconds: 60
  max-buffer-megabytes-per-player: 64
  replay-retention-days: 0
```

A report is accepted once packet capture is installed and the target has an initial world-state keyframe. The replay then contains the recorded frames available at report time. The keyframe interval is clamped to 1–600 seconds. Restart the server after changing it.

- `max-buffer-megabytes-per-player`: Per-player packet-memory limit (2–1024 MB, default 64). When reached, the recorder starts a new keyframe segment early; clips can be shorter than the configured interval, but memory remains bounded.
- `replay-retention-days`: Deletes replay files for resolved, dismissed and failed reports after this many days (default `0` = never, maximum 3650). Open and capturing reports are never deleted.

The packet capture handler runs on the player's Netty connection and forwards data into a bounded, thread-safe in-memory buffer. Replay serialization and file writing run asynchronously. Entity movement is recorded through the version-specific adapter as Flashback `move_entities` actions.

## Player command

```text
/report <Spieler> <Grund>
```

The target must be online, packet capture must be installed, and an initial keyframe must be available. A player cannot report themselves. The reason is limited by `reports.max-reason-length` (default 200 characters). Each reporter has a cooldown (default 60 seconds).

## Staff commands

| Command | Effect |
|---|---|
| `/reports` or `/reports list` | Opens the interactive staff GUI for players; the console receives a text list |
| `/reports view <ID>` | Opens the report detail GUI for players; the console receives text details |
| `/reports offend <ID>` | Invokes the existing `/offend <player>` command as the staff sender; normal permission and Bedrock checks still apply |
| `/reports resolve <ID>` | Marks a report as resolved |
| `/reports dismiss <ID>` | Dismisses a report |

Staff can request the replay directly from the report-details GUI when the That'sABan Replay Viewer client mod is installed. That'sABan streams the replay to the requesting client; manual server-file access is not required.

For recordings made on Minecraft 1.21.11, That'sABan uses the optional ViaVersion integration to translate configuration and gameplay packets to the requesting client's protocol before transfer (including 26.3 when the installed ViaVersion build supports that path). The original replay is never modified; the translated copy is temporary and is deleted after the transfer. Without ViaVersion, replay viewing is limited to clients using the same Minecraft protocol version as the recording. Replays recorded on other source versions are not converted by this translator.

## Permissions

- `thatsaban.report` (default: true): submit player reports.
- `thatsaban.reports` (default: op): list and manage reports.
- `thatsaban.reports.notify` (default: op): receive new-report notifications.
- `thatsaban.replay.view` (default: op): request replay files through the That'sABan Replay Viewer.

## Storage and privacy

Report metadata is stored in `plugins/ThatsABan/reports.yml`; replay files are stored under `plugins/ThatsABan/reports/`. Metadata includes reporter and target UUIDs/names, the reason, timestamp, status and replay path. Replays contain captured gameplay packets and may include player-visible chat or other in-game content.

Restrict access to the report directory and backups to trusted staff. Replay retention can be configured with `reports.replay-retention-days`; `0` keeps files indefinitely. The embedded Flashback engine does not send telemetry or upload clips anywhere.

## Attribution and license

The embedded recording engine is derived from [Zeffut/FlashbackServer](https://github.com/Zeffut/FlashbackServer), commit `2a1549593b78b4bce3cb3f9d48f9869d4e39c513`, under the MIT License. The full upstream license notice is included at `licenses/FlashbackServer-MIT-LICENSE`.
