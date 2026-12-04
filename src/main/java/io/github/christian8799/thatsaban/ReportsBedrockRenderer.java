package io.github.christian8799.thatsaban;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/** Native Bedrock Forms renderer for report review and moderation actions. */
final class ReportsBedrockRenderer {
    private static final int PAGE_SIZE = 6;
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.systemDefault());

    private final ThatsABan plugin;
    private final ReportManager reports;

    ReportsBedrockRenderer(ThatsABan plugin, ReportManager reports) {
        this.plugin = plugin;
        this.reports = reports;
    }

    void openList(Player player, int requestedPage) {
        if (!allowed(player)) return;
        List<ReportManager.ReportEntry> entries = openReports();
        int pages = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(0, Math.min(requestedPage, pages - 1));
        List<BedrockForms.Action> actions = new ArrayList<>();
        int start = page * PAGE_SIZE;
        int end = Math.min(entries.size(), start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            ReportManager.ReportEntry entry = entries.get(i);
            actions.add(new BedrockForms.Action("📄 #" + entry.id() + " · " + clean(entry.targetName(), 24)
                    + " · " + entry.status().name(), () -> openDetails(player, entry)));
        }
        if (entries.isEmpty()) actions.add(new BedrockForms.Action("No open reports", () -> {}));
        if (page > 0) actions.add(new BedrockForms.Action("⬅ Previous page", () -> openList(player, page - 1)));
        if (page + 1 < pages) actions.add(new BedrockForms.Action("Next page ➡", () -> openList(player, page + 1)));
        BedrockForms.show(plugin, player, "Reports · " + (page + 1) + "/" + pages,
                "STAFF REPORT CENTER\n" + entries.size() + " open or capturing reports"
                        + "\nSelect a report to inspect its details.", actions);
    }

    void openDetails(Player player, ReportManager.ReportEntry entry) {
        if (!allowed(player)) return;
        ReportManager.ReportEntry current = reports.find(entry.id());
        if (current == null) {
            openList(player, 0);
            return;
        }
        List<BedrockForms.Action> actions = new ArrayList<>();
        actions.add(new BedrockForms.Action("⬅ Back to reports", () -> openList(player, 0)));
        boolean replay = current.status() == ReportManager.Status.OPEN && current.replayPath() != null;
        if (replay && (player.hasPermission("thatsaban.replay.view")
                || player.hasPermission("thatsaban.reports") || player.hasPermission("thatsaban.admin"))) {
            actions.add(new BedrockForms.Action("▶ Request replay", () -> requestReplay(player, current.id())));
        }
        if (replay && player.hasPermission("thatsaban.offend")) {
            actions.add(new BedrockForms.Action("⚠ Offend…", () -> confirmOffend(player, current.id())));
        }
        if (player.hasPermission("thatsaban.reports") || player.hasPermission("thatsaban.admin")) {
            actions.add(new BedrockForms.Action("✓ Mark resolved", () -> {
                Bukkit.dispatchCommand(player, "reports resolve " + current.id());
                openList(player, 0);
            }));
            actions.add(new BedrockForms.Action("✕ Dismiss report", () -> {
                Bukkit.dispatchCommand(player, "reports dismiss " + current.id());
                openList(player, 0);
            }));
        }
        String content = "PLAYER: " + clean(current.targetName(), 48)
                + "\nUUID: " + current.targetId()
                + "\nREPORTED BY: " + clean(current.reporterName(), 48)
                + "\nTIME: " + DATE.format(Instant.ofEpochMilli(current.createdAt()))
                + "\nSTATUS: " + current.status().name()
                + "\n\nREASON\n" + clean(current.reason(), 500)
                + "\n\nREPLAY: " + (current.replayPath() == null ? "Unavailable" : "Saved");
        BedrockForms.show(plugin, player, "Report #" + current.id(), content, actions);
    }

    private void confirmOffend(Player player, String id) {
        ReportManager.ReportEntry current = reports.find(id);
        if (current == null || current.status() != ReportManager.Status.OPEN
                || current.replayPath() == null || !player.hasPermission("thatsaban.offend")) {
            openList(player, 0);
            return;
        }
        BedrockForms.show(plugin, player, "Confirm Offend",
                "Target: " + clean(current.targetName(), 48) + "\nReport: #" + current.id()
                        + "\n\nThis runs the existing /offend workflow. Review the report and replay first.",
                List.of(
                        new BedrockForms.Action("⚠ CONFIRM OFFEND", () -> {
                            ReportManager.ReportEntry latest = reports.find(id);
                            if (latest != null && latest.status() == ReportManager.Status.OPEN
                                    && latest.replayPath() != null && player.hasPermission("thatsaban.offend")) {
                                Bukkit.dispatchCommand(player, "reports offend " + id);
                            }
                            openList(player, 0);
                        }),
                        new BedrockForms.Action("Cancel", () -> openDetails(player, current))
                ));
    }

    private void requestReplay(Player player, String id) {
        ReportManager.ReportEntry current = reports.find(id);
        if (current == null || current.status() != ReportManager.Status.OPEN || current.replayPath() == null
                || (!player.hasPermission("thatsaban.replay.view")
                && !player.hasPermission("thatsaban.reports") && !player.hasPermission("thatsaban.admin"))) {
            player.sendMessage(plugin.messages().chat("You cannot request this replay."));
            openList(player, 0);
            return;
        }
        if (!plugin.requestReportReplay(player, id)) {
            player.sendMessage(plugin.messages().chat("The replay transfer bridge is unavailable."));
        }
        openDetails(player, current);
    }

    private boolean allowed(Player player) {
        if (!player.hasPermission("thatsaban.reports") && !player.hasPermission("thatsaban.admin")) {
            player.sendMessage(plugin.messages().chat("You do not have permission to view reports."));
            return false;
        }
        return true;
    }

    private List<ReportManager.ReportEntry> openReports() {
        return reports.reports().stream()
                .filter(entry -> entry.status() == ReportManager.Status.OPEN
                        || entry.status() == ReportManager.Status.CAPTURING)
                .toList();
    }

    private static String clean(String value, int max) {
        if (value == null || value.isBlank()) return "(empty)";
        String clean = value.replaceAll("[\\p{Cntrl}]", " ");
        return clean.length() <= max ? clean : clean.substring(0, max - 3) + "...";
    }
}
