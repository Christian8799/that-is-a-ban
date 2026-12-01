package io.github.christian8799.thatsaban;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.ActionButton;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;

/** Actual Minecraft Dialog API renderer; it does not open an inventory. */
final class SettingsDialogRenderer implements PlayerGuiRenderer {
    private final PlayerGuiSettings manager;

    SettingsDialogRenderer(PlayerGuiSettings manager) {
        this.manager = manager;
    }

    @Override
    public void openSettings(Player player, GuiVersion selected, boolean dialogSupported) {
        if (!dialogSupported) {
            manager.openV1(player);
            return;
        }

        Dialog dialog = Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(Component.text("Player Settings"))
                        .canCloseWithEscape(true)
                        .body(java.util.List.of(
                                io.papermc.paper.registry.data.dialog.DialogBody.plainMessage(
                                        Component.text("Choose how this player's menus should be displayed.",
                                                NamedTextColor.GRAY)),
                                io.papermc.paper.registry.data.dialog.DialogBody.plainMessage(
                                        Component.text("Selected: " + selected.name(), NamedTextColor.AQUA))
                        ))
                        .build())
                .type(DialogType.multiAction(java.util.List.of(
                        ActionButton.builder(Component.text("V1 · Inventory", NamedTextColor.WHITE))
                                .tooltip(Component.text("Use container-based menus"))
                                .action(DialogAction.customClick(Key.key("thatsaban:settings/v1"), null))
                                .build(),
                        ActionButton.builder(Component.text("V2 · Dialog", NamedTextColor.GREEN))
                                .tooltip(Component.text("Use dialog-based menus"))
                                .action(DialogAction.customClick(Key.key("thatsaban:settings/v2"), null))
                                .build()
                ), ActionButton.builder(Component.text("Close")).build(), 1))
        );
        player.showDialog(dialog);
    }
}
