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

grim:
  enabled: false
  min-violations: 1
  cooldown-seconds: 60
  max-clips-per-hour: 60
  ignored-checks: []
  notify-staff: true
  honeypot:
    enabled: false
    observe-seconds: 60
    rearm-hours: 3
```

A report is accepted once packet capture is installed and the target has an initial world-state keyframe. The replay then contains the recorded frames available at report time. The keyframe interval is clamped to 1–600 seconds. Restart the server after changing it.

- `max-buffer-megabytes-per-player`: Per-player packet-memory limit (2–1024 MB, default 64). When reached, the recorder starts a new keyframe segment early; clips can be shorter than the configured interval, but memory remains bounded.
- `replay-retention-days`: Deletes replay files for resolved, dismissed and failed reports after this many days (default `0` = never, maximum 3650). Open and capturing reports are never deleted.

The packet capture handler runs on the player's Netty connection and forwards data into a bounded, thread-safe in-memory buffer. Replay serialization and file writing run asynchronously. Entity movement is recorded through the version-specific adapter as Flashback `move_entities` actions.

## Automatic clips from GrimAC (honeypot)

After explicitly enabling `grim.enabled: true` and installing GrimAC, That'sABan saves a replay clip when Grim flags a player. The clip appears as a normal report with the reporter `GrimAC`, so staff review it with `/reports` and the Replay Viewer exactly like a player report. With `grim.honeypot.enabled: true` this works as a per-player cycle. Both the GrimAC integration and the honeypot are disabled by default:

1. **Observe.** The first eligible flag does not stop the player. For `grim.honeypot.observe-seconds` (60), GrimAC's handling of that player's flags is suppressed, so those flags do not trigger normal Grim setbacks or punishment. Staff with report permissions get a chat message when this starts.
2. **Clip.** When the time is up, the clip is saved as a report. Its reason lists how often each check flagged during the observation, for example `GrimAC honeypot, 60 s observed, 134 flags: Reach x80, Fly x54`. If the player disconnects during the observation, the clip is saved at that moment; open observations are also saved when the server stops.
3. **Enforce.** From then on GrimAC works normally for that player for `grim.honeypot.rearm-hours` (3). Flags in this phase are never intercepted.
4. **Arm again.** After the re-arm time the next eligible flag starts a new observation.

Things to know:

- A cheater really is not subject to Grim's normal flag handling for the observation time and can harm other players meanwhile. Keep `observe-seconds` as short as your evidence needs, and watch the staff message. The same applies to a false positive: that player is simply not corrected for that time.
- The clip holds one to two `reports.clip-window-seconds` of history, so `observe-seconds` is capped at the window. Use a window clearly above the observation (for example 90) if staff should also see the moments before the first flag.
- Grim sets players back through its flag system, which is what the honeypot suppresses. A few corrections that Grim makes without a flag (for example resyncs after a desync, or its elytra sprint exploit fix) still happen.
- The honeypot state is kept in memory. A server restart arms it again for everyone.
- Only eligible flags start an observation: the check's violation level (including this flag) must reach `grim.min-violations`, the check must not be in `grim.ignored-checks`, and a clip must be recordable (replay buffer ready). Otherwise GrimAC acts as usual. `grim.max-clips-per-hour` limits observations server-wide.
- With `grim.honeypot.enabled: false` the clip is saved immediately at the flag, GrimAC acts as usual, and `grim.cooldown-seconds` rate limits clips per player.

Technical notes:

- The integration uses Grim's public event API through reflection. GrimAC stays optional and nothing is compiled against it; if Grim's API changes incompatibly, the trigger logs a warning and reports keep working. If anything fails while handling a flag, GrimAC keeps acting (the integration fails open).
- Grim reports a flag before it applies its punishment, so in immediate mode the clip is captured even if the player is kicked or banned for that very flag.
- Automatic reports are stored, retained and deleted like all other reports (`reports.replay-retention-days`).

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

Report metadata is stored in `plugins/ThatsABan/reports.yml`; replay files are stored under `plugins/ThatsABan/reports/`. Metadata includes reporter and target UUIDs/names, the reason, timestamp, status and replay path. Replays contain captured gameplay packets and may include player-visible chat or other in-game content. With the GrimAC integration enabled, clips are also created automatically for flagged players without any player report; mention this in your privacy notice and set a retention period.

Restrict access to the report directory and backups to trusted staff. Replay retention can be configured with `reports.replay-retention-days`; `0` keeps files indefinitely. The embedded Flashback engine does not send telemetry or upload clips anywhere.

## Attribution and license

The embedded recording engine is derived from [Zeffut/FlashbackServer](https://github.com/Zeffut/FlashbackServer), commit `2a1549593b78b4bce3cb3f9d48f9869d4e39c513`, under the MIT License. The full upstream license notice is included at `licenses/FlashbackServer-MIT-LICENSE`.
