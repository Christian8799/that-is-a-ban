package io.github.christian8799.thatsaban;

import net.kyori.adventure.text.Component;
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

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Interactive, permission-aware account network browser. */
final class AccountNetworkMenu implements Listener {
    private static final int[] EXTRA_ACCOUNT_SLOTS = {45, 46, 47, 48, 50, 51, 52, 53};
    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault());

    private final ThatsABan plugin;
    private final LinkStore store;
    private final PlayerGuiSettings guiSettings;
    private final AccountNetworkDialogRenderer dialogRenderer;
    private final AccountNetworkBedrockRenderer bedrockRenderer;

    AccountNetworkMenu(ThatsABan plugin, LinkStore store, PlayerGuiSettings guiSettings) {
        this.plugin = plugin;
        this.store = store;
        this.guiSettings = guiSettings;
        this.dialogRenderer = new AccountNetworkDialogRenderer(plugin, store);
        this.bedrockRenderer = new AccountNetworkBedrockRenderer(plugin, store);
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    void open(Player viewer, UUID rootId, int depth) {
        if (BedrockForms.isBedrock(plugin, viewer)) { bedrockRenderer.open(viewer, rootId, depth); return; }
        if (guiSettings.shouldUseV2(viewer)) {
            dialogRenderer.open(viewer, rootId, depth);
            return;
        }
        if (!viewer.hasPermission("thatsaban.network") && !viewer.hasPermission("thatsaban.admin")) {
            viewer.sendMessage(plugin.messages().chat("Missing permission: thatsaban.network."));
            return;
        }
        if (!plugin.getConfig().getBoolean("alt-detection.enabled", false)) {
            viewer.sendMessage(plugin.messages().chat("Alt-account detection is disabled."));
            return;
        }
        LinkStore.NetworkSnapshot graph = store.network(rootId, depth, 50);
        List<LinkStore.NetworkEntry> entries = graph.accounts();
        MenuHolder holder = new MenuHolder(rootId, depth);
        Inventory inventory = Bukkit.createInventory(holder, 54, MenuUi.title("ACCOUNT NETWORK"));
        holder.inventory = inventory;
        MenuUi.fill(inventory);

        boolean showNames = viewer.hasPermission("thatsaban.view-linked-accounts")
                || viewer.hasPermission("thatsaban.admin");
        String rootName = showNames && store.nameOf(rootId) != null
                ? store.nameOf(rootId) : rootId.toString();
        inventory.setItem(4, MenuUi.item(Material.COMPASS, "§b§l" + rootName,
                "§7STARTING ACCOUNT",
                "§7Maximum depth: §f" + depth,
                "§7Connections: §f" + entries.size() + (graph.truncated() ? "+" : ""),
                "§8Select a player head to inspect their network."));

        for (int index = 0; index < entries.size(); index++) {
            LinkStore.NetworkEntry entry = entries.get(index);
            String displayName = showNames && entry.name() != null
                    ? entry.name() : entry.uuid().toString();
            String viaName = showNames && store.nameOf(entry.connectedVia()) != null
                    ? store.nameOf(entry.connectedVia()) : entry.connectedVia().toString();
            String lastSeen = entry.lastSeen() > 0L
                    ? DATE_FORMAT.format(Instant.ofEpochMilli(entry.lastSeen())) : "Unknown";
            int slot = accountSlot(index);
            holder.accountSlots.put(slot, entry.uuid());
            OfflinePlayer offline = Bukkit.getOfflinePlayer(entry.uuid());
            ItemStack head = new ItemStack(Material.PLAYER_HEAD);
            SkullMeta meta = (SkullMeta) head.getItemMeta();
            meta.setOwningPlayer(offline);
            MenuUi.style(meta, (entry.depth() == 1 ? "§a" : "§e") + displayName,
                    "§7Relation: " + (entry.depth() == 1 ? "§aDirect" : "§eIndirect"),
                    "§7Depth: §f" + entry.depth(),
                    "§7Connected via: §f" + viaName,
                    "§7Shared IP HMACs: §f" + entry.sharedIpCount(),
                    "§7Last seen: §f" + lastSeen,
                    "§8Select to open this account's network");
            head.setItemMeta(meta);
            inventory.setItem(slot, head);
        }

        if (entries.isEmpty()) {
            inventory.setItem(22, MenuUi.item(Material.BARRIER, "§c§lNO CONNECTIONS FOUND",
                    "§7No linked accounts were found",
                    "§7within the configured retention period."));
        }
        inventory.setItem(49, MenuUi.item(Material.BARRIER, "§cCLOSE"));
        viewer.openInventory(inventory);
    }

    private int accountSlot(int index) {
        if (index < 4) return index;
        if (index < 44) return index + 1;
        return EXTRA_ACCOUNT_SLOTS[index - 44];
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof MenuHolder holder)) return;
        event.setCancelled(true);
        if (event.getClickedInventory() != event.getView().getTopInventory()) return;

        int slot = event.getRawSlot();
        UUID selected = holder.accountSlots.get(slot);
        if (selected != null) {
            open(player, selected, holder.depth);
            return;
        }
        if (slot == 49) {
            player.closeInventory();
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof MenuHolder) {
            event.setCancelled(true);
        }
    }

    private static final class MenuHolder implements InventoryHolder {
        private final UUID rootId;
        private final int depth;
        private final Map<Integer, UUID> accountSlots = new HashMap<>();
        private Inventory inventory;

        private MenuHolder(UUID rootId, int depth) {
            this.rootId = rootId;
            this.depth = depth;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }
}
