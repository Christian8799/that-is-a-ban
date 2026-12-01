package io.github.christian8799.thatsaban;

import org.bukkit.entity.Player;

/** Renderer contract: GUI actions are handled by the manager, not by a renderer. */
interface PlayerGuiRenderer {
    void openSettings(Player player, GuiVersion selected, boolean dialogSupported);
}
