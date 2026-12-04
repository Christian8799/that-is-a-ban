package io.github.christian8799.thatsaban;

import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Dialog API V2 renderer for the privacy-aware account network browser. */
final class AccountNetworkDialogRenderer implements Listener {
    private static final int PAGE_SIZE = 8;
    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault());

    private final ThatsABan plugin;
    private final LinkStore store;
    private final Map<UUID, Deque<UUID>> navigation = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> selectedDepth = new ConcurrentHashMap<>();

    AccountNetworkDialogRenderer(ThatsABan plugin, LinkStore store) {
        this.plugin = plugin;
        this.store = store;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    void open(Player viewer, UUID rootId, int depth) {
        if (!allowed(viewer)) return;
        if (depth < 1 || depth > 3) {
            viewer.sendMessage(plugin.messages().chat(Component.text("Network depth must be between 1 and 3.", NamedTextColor.RED)));
            return;
        }
        Deque<UUID> stack = new ArrayDeque<>();
        stack.push(rootId);
        navigation.put(viewer.getUniqueId(), stack);
        selectedDepth.put(viewer.getUniqueId(), depth);
        render(viewer, rootId, depth, 0);
    }

    private boolean allowed(Player viewer) {
        if (!viewer.hasPermission("thatsaban.network") && !viewer.hasPermission("thatsaban.admin")) {
            viewer.sendMessage(plugin.messages().chat(Component.text("Missing permission: thatsaban.network.", NamedTextColor.RED)));
            return false;
        }
        if (!plugin.getConfig().getBoolean("alt-detection.enabled", false)) {
            viewer.sendMessage(plugin.messages().chat(Component.text("Alt-account detection is disabled.", NamedTextColor.RED)));
            return false;
        }
        return true;
    }

    private void render(Player viewer, UUID rootId, int depth, int requestedPage) {
        if (!allowed(viewer)) return;
        LinkStore.NetworkSnapshot graph = store.network(rootId, depth, 50);
        List<LinkStore.NetworkEntry> entries = graph.accounts();
        int pages = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(0, Math.min(requestedPage, pages - 1));
        boolean showNames = viewer.hasPermission("thatsaban.view-linked-accounts")
                || viewer.hasPermission("thatsaban.admin");
        String rootName = showNames && store.nameOf(rootId) != null
                ? store.nameOf(rootId) : rootId.toString();

        List<DialogBody> body = new ArrayList<>();
        body.add(DialogBody.plainMessage(Component.text("Starting account: " + rootName, NamedTextColor.AQUA)));
        body.add(DialogBody.plainMessage(Component.text(
                "Maximum depth: " + depth + " · Linked accounts: " + entries.size()
                        + (graph.truncated() ? "+" : ""), NamedTextColor.GRAY)));
        body.add(DialogBody.plainMessage(Component.text(
                "Connections are indicators for staff review, not proof of shared ownership.",
                NamedTextColor.YELLOW)));

        List<ActionButton> actions = new ArrayList<>();
        int start = page * PAGE_SIZE;
        int end = Math.min(entries.size(), start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            LinkStore.NetworkEntry entry = entries.get(i);
            String displayName = showNames && entry.name() != null
                    ? entry.name() : entry.uuid().toString();
            String viaName = showNames && store.nameOf(entry.connectedVia()) != null
                    ? store.nameOf(entry.connectedVia()) : entry.connectedVia().toString();
            String relation = entry.depth() == 1 ? "Direct" : "Indirect";
            String lastSeen = entry.lastSeen() > 0L
                    ? DATE_FORMAT.format(Instant.ofEpochMilli(entry.lastSeen())) : "Unknown";
            String tooltip = relation + " · Depth " + entry.depth()
                    + " · Via " + viaName + " · Shared IP HMACs " + entry.sharedIpCount()
                    + " · Last seen " + lastSeen;
            actions.add(button(displayName, tooltip, "thatsaban:network/open/" + entry.uuid()));
        }
        if (entries.isEmpty()) {
            body.add(DialogBody.plainMessage(Component.text(
                    "No stored connections were found within the retention period.", NamedTextColor.GRAY)));
        }
        if (page > 0) actions.add(button("Previous page", "Show the previous page",
                "thatsaban:network/page/" + (page - 1)));
        if (page + 1 < pages) actions.add(button("Next page", "Show the next page",
                "thatsaban:network/page/" + (page + 1)));
        Deque<UUID> stack = navigation.get(viewer.getUniqueId());
        if (stack != null && stack.size() > 1) {
            actions.add(button("Back", "Return to the previous account", "thatsaban:network/back"));
        }
        show(viewer, "Account Network · " + (page + 1) + "/" + pages, body, actions);
    }

    private void show(Player player, String title, List<DialogBody> body, List<ActionButton> actions) {
        Dialog dialog = Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(Component.text(title))
                        .canCloseWithEscape(true)
                        .body(body)
                        .build())
                .type(DialogType.multiAction(actions,
                        ActionButton.builder(Component.text("Close")).build(), 2)));
        player.showDialog(dialog);
    }

    private ActionButton button(String label, String tooltip, String key) {
        return ActionButton.builder(Component.text(label))
                .tooltip(Component.text(tooltip))
                .action(DialogAction.customClick(Key.key(key), null))
                .build();
    }

    @EventHandler
    public void onDialogClick(PlayerCustomClickEvent event) {
        String key = event.getIdentifier().asString();
        if (!key.startsWith("thatsaban:network/")) return;
        if (!(event.getCommonConnection() instanceof PlayerGameConnection connection)) return;
        Player player = connection.getPlayer();
        if (!allowed(player)) return;
        String action = key.substring("thatsaban:network/".length());
        Deque<UUID> stack = navigation.get(player.getUniqueId());
        if (stack == null || stack.isEmpty()) return;
        UUID rootId = stack.peek();
        int depth = selectedDepth.getOrDefault(player.getUniqueId(), 3);
        if (action.startsWith("page/")) {
            try {
                render(player, rootId, depth, Integer.parseInt(action.substring("page/".length())));
            } catch (NumberFormatException ignored) {
                render(player, rootId, depth, 0);
            }
        } else if (action.startsWith("open/")) {
            try {
                UUID selected = UUID.fromString(action.substring("open/".length()));
                stack.push(selected);
                render(player, selected, depth, 0);
            } catch (IllegalArgumentException ignored) {
                player.sendMessage(plugin.messages().chat(Component.text("Invalid account selection.", NamedTextColor.RED)));
            }
        } else if (action.equals("back")) {
            if (stack.size() > 1) stack.pop();
            render(player, stack.peek(), depth, 0);
        }
    }
}
