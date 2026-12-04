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
import java.util.ArrayList;
import java.util.List;

/** Dialog renderer for the existing reports workflow. Actions are dispatched
 * through /reports so its permission checks and persistence remain canonical. */
final class ReportsDialogRenderer implements Listener {
    private static final int PAGE_SIZE = 8;
    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault());

    private final ThatsABan plugin;
    private final ReportManager reports;

    ReportsDialogRenderer(ThatsABan plugin, ReportManager reports) {
        this.plugin = plugin;
        this.reports = reports;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    void openList(Player player, int requestedPage) {
        List<ReportManager.ReportEntry> entries = reports.reports().stream()
                .filter(entry -> entry.status() == ReportManager.Status.OPEN
                        || entry.status() == ReportManager.Status.CAPTURING)
                .toList();
        int pages = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(0, Math.min(requestedPage, pages - 1));
        List<ActionButton> actions = new ArrayList<>();
        int start = page * PAGE_SIZE;
        int end = Math.min(entries.size(), start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            ReportManager.ReportEntry entry = entries.get(i);
            String label = "#" + entry.id() + " · " + entry.targetName() + " · " + entry.status().name();
            actions.add(button(label, "View report details",
                    "thatsaban:reports/view/" + entry.id()));
        }
        if (entries.isEmpty()) {
            actions.add(ActionButton.builder(Component.text("No reports found", NamedTextColor.GRAY)).build());
        }
        if (page > 0) actions.add(button("Previous page", "Go to the previous page",
                "thatsaban:reports/list/" + (page - 1)));
        if (page + 1 < pages) actions.add(button("Next page", "Go to the next page",
                "thatsaban:reports/list/" + (page + 1)));

        show(player, "Reports · " + (page + 1) + "/" + pages,
                List.of(DialogBody.plainMessage(Component.text(
                        entries.size() + " reports · Select an entry to review it.", NamedTextColor.GRAY))),
                actions);
    }

    void openDetails(Player player, ReportManager.ReportEntry entry) {
        List<DialogBody> body = List.of(
                DialogBody.plainMessage(Component.text("Player: " + entry.targetName(), NamedTextColor.WHITE)),
                DialogBody.plainMessage(Component.text("Player UUID: " + entry.targetId(), NamedTextColor.GRAY)),
                DialogBody.plainMessage(Component.text("Reported by: " + entry.reporterName(), NamedTextColor.WHITE)),
                DialogBody.plainMessage(Component.text("Time: "
                        + DATE_FORMAT.format(Instant.ofEpochMilli(entry.createdAt())), NamedTextColor.GRAY)),
                DialogBody.plainMessage(Component.text("Status: " + entry.status().name(), NamedTextColor.YELLOW)),
                DialogBody.plainMessage(Component.text("Reason: " + safe(entry.reason()), NamedTextColor.WHITE)),
                DialogBody.plainMessage(Component.text(entry.replayPath() == null
                        ? "Replay: unavailable" : "Replay: saved", NamedTextColor.GRAY))
        );
        List<ActionButton> actions = new ArrayList<>();
        actions.add(button("Back to reports", "Return to the report list",
                "thatsaban:reports/list/0"));
        if (entry.status() == ReportManager.Status.OPEN && entry.replayPath() != null
                && (player.hasPermission("thatsaban.replay.view")
                || player.hasPermission("thatsaban.reports") || player.hasPermission("thatsaban.admin"))) {
            actions.add(button("Request replay", "Send the saved replay to your client",
                    "thatsaban:reports/replay/" + entry.id()));
        }
        if (entry.status() == ReportManager.Status.OPEN && entry.replayPath() != null
                && player.hasPermission("thatsaban.offend")) {
            actions.add(button("Offend", "Run the existing /offend workflow",
                    "thatsaban:reports/offend/" + entry.id()));
        }
        if (player.hasPermission("thatsaban.reports") || player.hasPermission("thatsaban.admin")) {
            actions.add(button("Mark resolved", "Mark this report as reviewed",
                    "thatsaban:reports/resolve/" + entry.id()));
            actions.add(button("Dismiss", "Dismiss this report",
                    "thatsaban:reports/dismiss/" + entry.id()));
        }
        show(player, "Report #" + entry.id(), body, actions);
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
        if (!key.startsWith("thatsaban:reports/")) return;
        if (!(event.getCommonConnection() instanceof PlayerGameConnection connection)) return;
        Player player = connection.getPlayer();
        String[] parts = key.substring("thatsaban:reports/".length()).split("/", 2);
        if (parts.length != 2) return;
        String action = parts[0];
        String value = parts[1];
        switch (action) {
            case "list" -> {
                try { openList(player, Integer.parseInt(value)); }
                catch (NumberFormatException ignored) { openList(player, 0); }
            }
            case "view" -> {
                ReportManager.ReportEntry entry = reports.find(value);
                if (entry == null) {
                    player.sendMessage(plugin.messages().chat(Component.text("This report no longer exists.", NamedTextColor.RED)));
                    openList(player, 0);
                } else openDetails(player, entry);
            }
            case "replay" -> {
                ReportManager.ReportEntry entry = reports.find(value);
                if (entry == null || entry.status() != ReportManager.Status.OPEN || entry.replayPath() == null
                        || (!player.hasPermission("thatsaban.replay.view")
                        && !player.hasPermission("thatsaban.reports")
                        && !player.hasPermission("thatsaban.admin"))) {
                    player.sendMessage(plugin.messages().chat(Component.text("You cannot request this replay.", NamedTextColor.RED)));
                    return;
                }
                if (!plugin.requestReportReplay(player, value)) {
                    player.sendMessage(plugin.messages().chat(Component.text("The replay transfer bridge is unavailable.", NamedTextColor.RED)));
                }
                openDetails(player, entry);
            }
            case "offend", "resolve", "dismiss" -> {
                // Reuse the established command implementation for all validation and permissions.
                Bukkit.dispatchCommand(player, "reports " + action + " " + value);
                ReportManager.ReportEntry entry = reports.find(value);
                if (entry != null) openDetails(player, entry);
                else openList(player, 0);
            }
            default -> { }
        }
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) return "(empty)";
        String clean = value.replaceAll("[\\p{Cntrl}]", " ");
        return clean.length() <= 240 ? clean : clean.substring(0, 237) + "...";
    }
}
