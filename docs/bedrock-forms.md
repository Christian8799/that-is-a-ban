# Native Bedrock Forms

ThatsABan automatically uses native Bedrock Forms for Bedrock players detected
through Floodgate or the Geyser Spigot API. Java players continue to use their
selected V1 inventory menus or V2 Paper Dialogs.

## Requirements

- Geyser and Floodgate must be installed and configured for Bedrock connections.
- For the Floodgate integration, Floodgate must be available on the Paper backend
  where ThatsABan is running. On proxy networks, configure Floodgate forwarding
  and install the backend Floodgate plugin/API as described by GeyserMC.
- ThatsABan does not bundle or shade Floodgate or Cumulus. If neither API is
  available, Java GUI behavior remains unchanged.

## Included Bedrock screens

- **Player Settings:** explains that Bedrock always uses native forms and lets
  players choose their saved Java GUI preference.
- **Reports:** paginated open-report overview, report details, replay requests,
  resolve/dismiss actions, and a separate Offend confirmation screen.
- **Account Network:** paginated linked-account list, privacy-aware names,
  account details, nested navigation, and back navigation.
- **Admin Spectator:** current target overview, paginated online-player selection,
  Reports shortcut, and a separate Offend confirmation screen.

All form callbacks are scheduled onto the Bukkit server thread. Existing command
handlers and permission checks remain authoritative for moderation actions.
