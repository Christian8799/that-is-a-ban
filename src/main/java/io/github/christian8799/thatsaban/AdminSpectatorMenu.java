package io.github.christian8799.thatsaban;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Plugin-owned admin controls. The vanilla spectator hotbar is client-side and
 * cannot be extended by a Paper plugin, so these controls use a separate GUI.
 */
final class AdminSpectatorMenu implements Listener {
    private static final int PLAYER_SLOTS = 45;

    private final ThatsABan plugin;
    private final AdminSpectatorManager manager;
    private final PlayerGuiSettings guiSettings;
    private final AdminSpectatorDialogRenderer dialogRenderer;
    private final AdminSpectatorBedrockRenderer bedrockRenderer;

    AdminSpectatorMenu(ThatsABan plugin, AdminSpectatorManager manager, PlayerGuiSettings guiSettings) {
        this.plugin = plugin;
        this.manager = manager;
        this.guiSettings = guiSettings;
        this.dialogRenderer = new AdminSpectatorDialogRenderer(plugin, manager);
        this.bedrockRenderer = new AdminSpectatorBedrockRenderer(plugin, manager);
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    void openMain(Player player) {
        if (BedrockForms.isBedrock(plugin, player)) { bedrockRenderer.openMain(player); return; }
        if (guiSettings.shouldUseV2(player)) {
            dialogRenderer.openMain(player);
            return;
        }
        if (!player.hasPermission("thatsaban.spectator") || !manager.isObserving(player)) {
            player.sendMessage("You must be in an active admin observation to open this menu.");
            return;
        }

        MenuHolder holder = new MenuHolder(MenuType.MAIN, 0, null);
        Inventory inventory = create(holder, "ADMIN SPECTATOR");
        inventory.setItem(0, MenuUi.item(Material.COMPASS, "§b§lQUICK TELEPORT",
                "§7Choose another online player",
                "§7to switch your observation target."));
        inventory.setItem(1, MenuUi.item(Material.WRITABLE_BOOK, "§e§lREPORTS",
                "§7Open the staff report overview."));
        inventory.setItem(2, MenuUi.item(Material.ANVIL, "§c§lOFFEND",
                "§7Review the observed player and",
                "§7confirm before running /offend."));
        inventory.setItem(8, MenuUi.item(Material.BARRIER, "§cCLOSE",
                "§7Close this menu."));
        player.openInventory(inventory);
    }

    private void openPlayerSelection(Player player, int requestedPage) {
        List<? extends Player> online = Bukkit.getOnlinePlayers().stream()
                .filter(target -> !target.getUniqueId().equals(player.getUniqueId()))
                .sorted(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER))
                .toList();
        int pages = Math.max(1, (online.size() + PLAYER_SLOTS - 1) / PLAYER_SLOTS);
        int page = Math.max(0, Math.min(requestedPage, pages - 1));

        MenuHolder holder = new MenuHolder(MenuType.PLAYERS, page, null);
        Inventory inventory = create(holder, "PLAYER SELECTION · " + (page + 1) + "/" + pages);
        int start = page * PLAYER_SLOTS;
        int end = Math.min(online.size(), start + PLAYER_SLOTS);
        for (int index = start; index < end; index++) {
            Player target = online.get(index);
            int slot = index - start;
            holder.playerSlots.put(slot, target.getUniqueId());
            inventory.setItem(slot, playerHead(target,
                    "§a" + target.getName(),
                    "§7ONLINE PLAYER",
                    "§7Select to observe this player."));
        }

        if (online.isEmpty()) {
            inventory.setItem(22, MenuUi.item(Material.BARRIER, "§c§lNO PLAYERS AVAILABLE",
                    "§7There are no other players online."));
        }
        inventory.setItem(45, MenuUi.item(Material.ARROW, "§ePREVIOUS PAGE",
                page == 0 ? "§8You are on the first page." : "§7Go to the previous page."));
        inventory.setItem(49, MenuUi.item(Material.BARRIER, "§cBACK",
                "§7Return to the admin menu."));
        inventory.setItem(53, MenuUi.item(Material.ARROW, "§eNEXT PAGE",
                page + 1 >= pages ? "§8You are on the last page." : "§7Go to the next page."));
        player.openInventory(inventory);
    }

    private void openOffendConfirmation(Player player) {
        if (!player.hasPermission("thatsaban.offend")) {
            player.sendMessage("Missing permission: thatsaban.offend.");
            return;
        }
        Player target = manager.currentTarget(player);
        if (target == null) {
            player.sendMessage("You are not currently spectating a player.");
            return;
        }

        MenuHolder holder = new MenuHolder(MenuType.OFFEND_CONFIRM, 0, target.getUniqueId());
        Inventory inventory = create(holder, "CONFIRM OFFEND");
        inventory.setItem(2, MenuUi.item(Material.LIME_WOOL, "§a§lCONFIRM OFFEND",
                "§7Run /offend for " + target.getName() + ".",
                "§7This changes the player's Layer 2 status."));
        inventory.setItem(4, playerHead(target,
                "§eCURRENT TARGET: " + target.getName(),
                "§7Target UUID: §f" + target.getUniqueId(),
                "§7Verify the selected player before confirming."));
        inventory.setItem(6, MenuUi.item(Material.RED_WOOL, "§c§lCANCEL",
                "§7Return without taking action."));
        player.openInventory(inventory);
    }

    private Inventory create(MenuHolder holder, String title) {
        Inventory inventory = Bukkit.createInventory(holder,
                holder.type == MenuType.MAIN || holder.type == MenuType.OFFEND_CONFIRM ? 9 : 54,
                MenuUi.title(title));
        holder.inventory = inventory;
        MenuUi.fill(inventory);
        return inventory;
    }

    private ItemStack playerHead(OfflinePlayer owner, String name, String... lore) {
        ItemStack stack = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) stack.getItemMeta();
        meta.setOwningPlayer(owner);
        MenuUi.style(meta, name, lore);
        stack.setItemMeta(meta);
        return stack;
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder() instanceof MenuHolder holder)) return;

        event.setCancelled(true);
        if (event.getClickedInventory() != top) return;
        int slot = event.getRawSlot();

        switch (holder.type) {
            case MAIN -> {
                if (slot == 0) openPlayerSelection(player, 0);
                else if (slot == 1) {
                    player.closeInventory();
                    Bukkit.dispatchCommand(player, "reports");
                } else if (slot == 2) openOffendConfirmation(player);
                else if (slot == 8) player.closeInventory();
            }
            case PLAYERS -> {
                if (slot >= 0 && slot < PLAYER_SLOTS) {
                    UUID targetId = holder.playerSlots.get(slot);
                    Player target = targetId == null ? null : Bukkit.getPlayer(targetId);
                    if (target == null) {
                        player.sendMessage("That player is no longer online.");
                        openPlayerSelection(player, holder.page);
                    } else if (manager.switchTarget(player, target)) {
                        player.sendMessage("Now spectating: " + target.getName());
                        openMain(player);
                    } else {
                        player.sendMessage("Could not switch spectator target.");
                    }
                } else if (slot == 45 && holder.page > 0) {
                    openPlayerSelection(player, holder.page - 1);
                } else if (slot == 49) {
                    openMain(player);
                } else if (slot == 53) {
                    openPlayerSelection(player, holder.page + 1);
                }
            }
            case OFFEND_CONFIRM -> {
                if (slot == 2) {
                    if (!player.hasPermission("thatsaban.offend")) {
                        player.closeInventory();
                        player.sendMessage("Missing permission: thatsaban.offend.");
                        return;
                    }
                    Player currentTarget = manager.currentTarget(player);
                    if (currentTarget == null || !currentTarget.getUniqueId().equals(holder.targetId)) {
                        player.closeInventory();
                        player.sendMessage("The observed player changed or went offline. Offend was not executed.");
                        return;
                    }
                    player.closeInventory();
                    Bukkit.dispatchCommand(player, "offend " + currentTarget.getName());
                } else if (slot == 6) {
                    openMain(player);
                }
            }
        }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof MenuHolder) {
            event.setCancelled(true);
        }
    }

    private enum MenuType {
        MAIN, PLAYERS, OFFEND_CONFIRM
    }

    private static final class MenuHolder implements InventoryHolder {
        private final MenuType type;
        private final int page;
        private final UUID targetId;
        private final Map<Integer, UUID> playerSlots = new HashMap<>();
        private Inventory inventory;

        private MenuHolder(MenuType type, int page, UUID targetId) {
            this.type = type;
            this.page = page;
            this.targetId = targetId;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }
}
