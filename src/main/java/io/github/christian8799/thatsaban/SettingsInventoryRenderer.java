package io.github.christian8799.thatsaban;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

final class SettingsInventoryRenderer implements PlayerGuiRenderer, Listener {
    private final PlayerGuiSettings manager;
    private final ThatsABan plugin;

    SettingsInventoryRenderer(ThatsABan plugin, PlayerGuiSettings manager) {
        this.plugin = plugin;
        this.manager = manager;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @Override
    public void openSettings(Player player, GuiVersion selected, boolean dialogSupported) {
        SettingsHolder holder = new SettingsHolder();
        Inventory inventory = Bukkit.createInventory(holder, 27,
                Component.text("Player Settings"));
        holder.inventory = inventory;
        MenuUi.fill(inventory);
        inventory.setItem(11, MenuUi.item(Material.CHEST,
                (selected == GuiVersion.V1 ? "§a§l" : "§f") + "GUI Version V1",
                "§7Container-based inventory menus",
                selected == GuiVersion.V1 ? "§aCurrently selected" : "§eClick to select"));
        inventory.setItem(15, MenuUi.item(dialogSupported ? Material.WRITABLE_BOOK : Material.BARRIER,
                (selected == GuiVersion.V2 ? "§a§l" : "§f") + "GUI Version V2",
                "§7Dialog-based menus",
                dialogSupported ? (selected == GuiVersion.V2 ? "§aCurrently selected" : "§eClick to select")
                        : "§cYour client does not support dialogs"));
        inventory.setItem(22, MenuUi.item(Material.BARRIER, "§cClose"));
        player.openInventory(inventory);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)
                || !(event.getView().getTopInventory().getHolder() instanceof SettingsHolder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;
        switch (event.getRawSlot()) {
            case 11 -> manager.select(player, GuiVersion.V1);
            case 15 -> manager.select(player, GuiVersion.V2);
            case 22 -> player.closeInventory();
            default -> { }
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof SettingsHolder) {
            event.setCancelled(true);
        }
    }

    private static final class SettingsHolder implements InventoryHolder {
        private Inventory inventory;
        @Override public Inventory getInventory() { return inventory; }
    }
}
