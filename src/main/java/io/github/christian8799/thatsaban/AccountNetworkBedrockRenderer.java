package io.github.christian8799.thatsaban;

import org.bukkit.entity.Player;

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

/** Native Bedrock Forms renderer for the privacy-aware account network. */
final class AccountNetworkBedrockRenderer {
    private static final int PAGE_SIZE = 6;
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault());

    private final ThatsABan plugin;
    private final LinkStore store;
    private final Map<UUID, Deque<UUID>> navigation = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> depths = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> pages = new ConcurrentHashMap<>();

    AccountNetworkBedrockRenderer(ThatsABan plugin, LinkStore store) {
        this.plugin = plugin;
        this.store = store;
    }

    void open(Player viewer, UUID rootId, int depth) {
        if (!allowed(viewer)) return;
        if (depth < 1 || depth > 3) {
            viewer.sendMessage(plugin.messages().chat("Network depth must be between 1 and 3."));
            return;
        }
        Deque<UUID> stack = new ArrayDeque<>();
        stack.push(rootId);
        navigation.put(viewer.getUniqueId(), stack);
        depths.put(viewer.getUniqueId(), depth);
        render(viewer, rootId, depth, 0);
    }

    private void render(Player viewer, UUID rootId, int depth, int requestedPage) {
        if (!allowed(viewer)) return;
        LinkStore.NetworkSnapshot graph = store.network(rootId, depth, 50);
        List<LinkStore.NetworkEntry> entries = graph.accounts();
        int pageCount = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(0, Math.min(requestedPage, pageCount - 1));
        pages.put(viewer.getUniqueId(), page);
        boolean showNames = viewer.hasPermission("thatsaban.view-linked-accounts")
                || viewer.hasPermission("thatsaban.admin");
        String rootName = showNames && store.nameOf(rootId) != null
                ? store.nameOf(rootId) : rootId.toString();
        List<BedrockForms.Action> actions = new ArrayList<>();
        int start = page * PAGE_SIZE;
        int end = Math.min(entries.size(), start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            LinkStore.NetworkEntry entry = entries.get(i);
            String display = showNames && entry.name() != null ? entry.name() : entry.uuid().toString();
            actions.add(new BedrockForms.Action(
                    (entry.depth() == 1 ? "🟢 Direct · " : "🟡 Indirect · ") + shorten(display, 28),
                    () -> showAccount(viewer, entry, rootId, depth)));
        }
        if (entries.isEmpty()) actions.add(new BedrockForms.Action("No linked accounts", () -> {}));
        if (page > 0) actions.add(new BedrockForms.Action("⬅ Previous page", () -> render(viewer, rootId, depth, page - 1)));
        if (page + 1 < pageCount) actions.add(new BedrockForms.Action("Next page ➡", () -> render(viewer, rootId, depth, page + 1)));
        Deque<UUID> stack = navigation.get(viewer.getUniqueId());
        if (stack != null && stack.size() > 1) {
            actions.add(new BedrockForms.Action("⬅ Back to previous account", () -> {
                Deque<UUID> current = navigation.get(viewer.getUniqueId());
                if (current != null && current.size() > 1) current.pop();
                Deque<UUID> updated = navigation.get(viewer.getUniqueId());
                if (updated != null && !updated.isEmpty()) render(viewer, updated.peek(), depth, 0);
            }));
        }
        BedrockForms.show(plugin, viewer, "Account Network · " + (page + 1) + "/" + pageCount,
                "STARTING ACCOUNT\n" + rootName + "\n\n" + entries.size()
                        + (graph.truncated() ? "+" : "") + " linked accounts"
                        + "\nMaximum depth: " + depth
                        + "\n\nConnections are indicators for staff review, not proof of shared ownership.",
                actions);
    }

    private void showAccount(Player viewer, LinkStore.NetworkEntry entry, UUID parent, int depth) {
        if (!allowed(viewer)) return;
        boolean showNames = viewer.hasPermission("thatsaban.view-linked-accounts")
                || viewer.hasPermission("thatsaban.admin");
        String name = showNames && entry.name() != null ? entry.name() : entry.uuid().toString();
        String via = showNames && store.nameOf(entry.connectedVia()) != null
                ? store.nameOf(entry.connectedVia()) : entry.connectedVia().toString();
        String lastSeen = entry.lastSeen() > 0 ? DATE.format(Instant.ofEpochMilli(entry.lastSeen())) : "Unknown";
        int page = pages.getOrDefault(viewer.getUniqueId(), 0);
        BedrockForms.show(plugin, viewer, "Linked Account",
                "ACCOUNT\n" + name + "\n\nRELATION: " + (entry.depth() == 1 ? "Direct" : "Indirect")
                        + "\nDEPTH: " + entry.depth() + "\nCONNECTED VIA: " + via
                        + "\nSHARED IP HMACS: " + entry.sharedIpCount() + "\nLAST SEEN: " + lastSeen
                        + "\n\nThese signals do not prove that accounts share an owner.",
                List.of(
                        new BedrockForms.Action("Open this account's network", () -> {
                            Deque<UUID> stack = navigation.get(viewer.getUniqueId());
                            if (stack != null) stack.push(entry.uuid());
                            render(viewer, entry.uuid(), depth, 0);
                        }),
                        new BedrockForms.Action("⬅ Back to account list", () -> render(viewer, parent, depth, page))
                ));
    }

    private boolean allowed(Player viewer) {
        if (!viewer.hasPermission("thatsaban.network") && !viewer.hasPermission("thatsaban.admin")) {
            viewer.sendMessage(plugin.messages().chat("Missing permission: thatsaban.network."));
            return false;
        }
        if (!plugin.getConfig().getBoolean("alt-detection.enabled", false)) {
            viewer.sendMessage(plugin.messages().chat("Alt-account detection is disabled."));
            return false;
        }
        return true;
    }

    private static String shorten(String value, int max) {
        if (value == null || value.isBlank()) return "(unknown)";
        return value.length() <= max ? value : value.substring(0, max - 3) + "...";
    }
}
