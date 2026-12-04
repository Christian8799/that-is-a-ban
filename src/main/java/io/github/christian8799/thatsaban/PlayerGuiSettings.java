package io.github.christian8799.thatsaban;

import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import net.kyori.adventure.key.Key;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

import java.util.UUID;

/** Shared settings/action layer used by both GUI renderers. */
final class PlayerGuiSettings implements Listener {
    private final ThatsABan plugin;
    private final PlayerSettingsStore settings;
    private final PlayerGuiRenderer v1;
    private final PlayerGuiRenderer v2;

    PlayerGuiSettings(ThatsABan plugin) {
        this.plugin = plugin;
        this.settings = new PlayerSettingsStore(plugin);
        this.v1 = new SettingsInventoryRenderer(plugin, this);
        this.v2 = new SettingsDialogRenderer(this);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    boolean shouldUseV2(Player player) {
        return settings.guiVersion(player.getUniqueId()) == GuiVersion.V2 && supportsDialogs(player);
    }

    void open(Player player) {
        if (BedrockForms.isBedrock(plugin, player)) { openBedrockSettings(player); return; }
        GuiVersion selected = settings.guiVersion(player.getUniqueId());
        if (selected == GuiVersion.V2 && supportsDialogs(player)) {
            v2.openSettings(player, selected, true);
        } else {
            v1.openSettings(player, selected, supportsDialogs(player));
        }
    }

    void openV1(Player player) {
        v1.openSettings(player, settings.guiVersion(player.getUniqueId()), supportsDialogs(player));
    }

    void select(Player player, GuiVersion version) {
        if (BedrockForms.isBedrock(plugin, player)) {
            settings.setGuiVersion(player.getUniqueId(), version);
            player.sendMessage(plugin.messages().chat("Java GUI preference set to " + version.name() + "."));
            openBedrockSettings(player);
            return;
        }
        if (version == GuiVersion.V2 && !supportsDialogs(player)) {
            player.sendMessage(plugin.messages().chat("Your client does not support Minecraft dialogs. V1 remains active."));
            openV1(player);
            return;
        }
        settings.setGuiVersion(player.getUniqueId(), version);
        player.sendMessage(plugin.messages().chat("GUI version set to " + version.name() + "."));
        open(player);
    }

    private void openBedrockSettings(Player player) {
        GuiVersion selected = settings.guiVersion(player.getUniqueId());
        BedrockForms.show(plugin, player, "Player Settings",
                "Your Bedrock interface always uses native Bedrock forms.\nJava GUI preference: "
                        + selected.name() + "\nThis preference is used if you later join with Java Edition.",
                java.util.List.of(
                        new BedrockForms.Action("Java GUI: V1 (classic)", () -> select(player, GuiVersion.V1)),
                        new BedrockForms.Action("Java GUI: V2 (dialogs)", () -> select(player, GuiVersion.V2))));
    }

    @EventHandler
    public void onDialogClick(PlayerCustomClickEvent event) {
        Key key = event.getIdentifier();
        if (!key.equals(Key.key("thatsaban:settings/v1"))
                && !key.equals(Key.key("thatsaban:settings/v2"))) return;
        if (!(event.getCommonConnection() instanceof PlayerGameConnection connection)) return;
        Player player = connection.getPlayer();
        if (key.equals(Key.key("thatsaban:settings/v1"))) select(player, GuiVersion.V1);
        else select(player, GuiVersion.V2);
    }

    /**
     * ViaVersion provides the actual negotiated client protocol when installed.
     * Without ViaVersion, Paper's direct connection is assumed to use the
     * server protocol (1.21.11+, which supports dialogs).
     */
    private boolean supportsDialogs(Player player) {
        // Bedrock clients do not speak the Java Edition dialog protocol.
        if (plugin.getServer().getPluginManager().isPluginEnabled("floodgate")) {
            try {
                Class<?> apiType = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
                Object api = apiType.getMethod("getInstance").invoke(null);
                Object result = apiType.getMethod("isFloodgatePlayer", UUID.class)
                        .invoke(api, player.getUniqueId());
                if (Boolean.TRUE.equals(result)) return false;
            } catch (ReflectiveOperationException | LinkageError ex) {
                plugin.getLogger().fine("Could not check Floodgate client type; using V1.");
                return false;
            }
        }

        if (plugin.getServer().getPluginManager().isPluginEnabled("ViaVersion")) {
            try {
                Class<?> via = Class.forName("com.viaversion.viaversion.api.Via");
                Object api = via.getMethod("getAPI").invoke(null);
                Class<?> apiType = Class.forName("com.viaversion.viaversion.api.ViaAPI");
                Object protocol = apiType.getMethod("getPlayerVersion", UUID.class)
                        .invoke(api, player.getUniqueId());
                if (protocol instanceof Number number) {
                    // Dialogs were introduced in Minecraft 1.21.6 (protocol 771).
                    return number.intValue() >= 771;
                }
                return false;
            } catch (ReflectiveOperationException | LinkageError ex) {
                plugin.getLogger().fine("Could not determine client protocol through ViaVersion; using V1.");
                return false;
            }
        }
        // Without ViaVersion, a direct connection uses the server's 1.21.11+ protocol.
        return true;
    }
}
