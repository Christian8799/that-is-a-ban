# Player GUI versions

Players can open their personal preferences with `/playersettings`.

The first preference is `gui-version` and is stored per UUID in
`plugins/ThatsABan/player-settings.yml`:

- `V1`: inventory/container menus.
- `V2`: Minecraft Dialog API menus.

Bedrock players joining through Floodgate receive native Bedrock Forms automatically.
Their interface does not use Java inventory menus or the Java Dialog API. The stored
V1/V2 preference remains the preference for a later Java Edition session.

The preference defaults to V1. Changing it never changes another player's
preference and does not force a server-wide migration.

## Client compatibility

V2 is selected only when the client supports Java Edition dialogs. If
ViaVersion is installed, the negotiated protocol is checked. Without
ViaVersion, a direct connection is treated as using the server's 1.21.11+
protocol. Floodgate clients are kept on V1. If capability detection fails,
the safe fallback is V1. The stored V2 preference is retained, so it can be
used automatically after the player joins with a compatible client.

## Development contract for menus

Every newly introduced menu must have both renderers:

- V1 renderer: inventory/container implementation.
- V2 renderer: actual Paper Dialog API implementation.

Keep menu data, permission checks, validation, and action handling in a
renderer-independent controller. Renderers only present the same available
actions in their respective UI. Do not duplicate permission checks in
individual buttons and do not implement V2 by opening an inventory.

Bedrock has a third, platform-native renderer based on Geyser/Floodgate Cumulus
Simple Forms. It is selected automatically for Bedrock connections. Reports, Account
Network, Admin Spectator, and Player Settings have dedicated Bedrock form flows with
pagination, nested details, back navigation, and confirmation screens for consequential
actions.

Existing menus are migrated incrementally. The reports overview and report-detail
workflow already have both renderers: V1 keeps the existing inventory menus,
while V2 uses actual dialogs. Report actions are routed through the existing
`/reports` command so its permission checks and persistence remain authoritative.
The Account Network browser and Admin Spectator controls also have native V2 dialog renderers. Account Network keeps privacy-aware name visibility, depth limits, linked-account details, pagination, and nested navigation. Admin Spectator keeps online-player selection, page navigation, report access, and explicit Offend confirmation. Both menus retain their original V1 inventory renderers for clients that cannot use dialogs.
