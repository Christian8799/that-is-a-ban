package io.github.christian8799.thatsaban;

import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.UUID;

/** Persists per-player preferences independently from the server-wide config. */
final class PlayerSettingsStore {
    private final File file;
    private final YamlConfiguration data;

    PlayerSettingsStore(ThatsABan plugin) {
        this.file = new File(plugin.getDataFolder(), "player-settings.yml");
        this.data = YamlConfiguration.loadConfiguration(file);
    }

    GuiVersion guiVersion(UUID playerId) {
        String value = data.getString(playerId + ".gui-version", "V1");
        try {
            return GuiVersion.valueOf(value.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return GuiVersion.V1;
        }
    }

    void setGuiVersion(UUID playerId, GuiVersion version) {
        data.set(playerId + ".gui-version", version.name());
        save();
    }

    private void save() {
        try {
            data.save(file);
        } catch (IOException ex) {
            throw new IllegalStateException("Could not save player settings.", ex);
        }
    }
}
