package io.github.christian8799.thatsaban;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Native Bedrock Forms renderer for protected admin spectator controls. */
final class AdminSpectatorBedrockRenderer {
    private static final int PAGE_SIZE = 6;

    private final ThatsABan plugin;
    private final AdminSpectatorManager manager;

    AdminSpectatorBedrockRenderer(ThatsABan plugin, AdminSpectatorManager manager) {
        this.plugin = plugin;
        this.manager = manager;
    }

    void openMain(Player player) {
        if (!canUse(player)) return;
        Player target = manager.currentTarget(player);
        List<BedrockForms.Action> actions = new ArrayList<>();
        actions.add(new BedrockForms.Action("🎯 Quick teleport · Select player", () -> openPlayers(player, 0)));
        actions.add(new BedrockForms.Action("📋 Reports · Staff report center",
                () -> Bukkit.dispatchCommand(player, "reports")));
        if (target != null && player.hasPermission("thatsaban.offend")) {
            actions.add(new BedrockForms.Action("⚠ Offend · Review and confirm",
                    () -> confirmOffend(player, target.getUniqueId())));
        }
        BedrockForms.show(plugin, player, "Admin Spectator",
                "PROTECTED OBSERVATION ACTIVE\nCurrent target: "
                        + (target == null ? "Unavailable" : target.getName())
                        + "\n\nChoose an action below.", actions);
    }

    private void openPlayers(Player player, int requestedPage) {
        if (!canUse(player)) return;
        List<? extends Player> online = Bukkit.getOnlinePlayers().stream()
                .filter(target -> !target.getUniqueId().equals(player.getUniqueId()))
                .sorted(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER))
                .toList();
        int pageCount = Math.max(1, (online.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(0, Math.min(requestedPage, pageCount - 1));
        List<BedrockForms.Action> actions = new ArrayList<>();
        int start = page * PAGE_SIZE;
        int end = Math.min(online.size(), start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            Player target = online.get(i);
            UUID targetId = target.getUniqueId();
            actions.add(new BedrockForms.Action("👤 " + target.getName(), () -> selectTarget(player, targetId)));
        }
        if (online.isEmpty()) actions.add(new BedrockForms.Action("No other players online", () -> {}));
        if (page > 0) actions.add(new BedrockForms.Action("⬅ Previous page", () -> openPlayers(player, page - 1)));
        if (page + 1 < pageCount) actions.add(new BedrockForms.Action("Next page ➡", () -> openPlayers(player, page + 1)));
        actions.add(new BedrockForms.Action("⬅ Back to Admin Spectator", () -> openMain(player)));
        BedrockForms.show(plugin, player, "Player Selection · " + (page + 1) + "/" + pageCount,
                online.size() + " other players online\nSelect a player to switch your observation target.",
                actions);
    }

    private void selectTarget(Player player, UUID targetId) {
        if (!canUse(player)) return;
        Player target = Bukkit.getPlayer(targetId);
        if (target == null || target.getUniqueId().equals(player.getUniqueId())) {
            player.sendMessage(plugin.messages().chat("That player is no longer available."));
            openPlayers(player, 0);
            return;
        }
        if (manager.switchTarget(player, target)) {
            player.sendMessage(plugin.messages().chat("Now spectating: " + target.getName()));
            openMain(player);
        } else {
            player.sendMessage(plugin.messages().chat("Could not switch spectator target."));
            openPlayers(player, 0);
        }
    }

    private void confirmOffend(Player player, UUID targetId) {
        if (!canUse(player) || !player.hasPermission("thatsaban.offend")) return;
        Player target = manager.currentTarget(player);
        if (target == null || !target.getUniqueId().equals(targetId)) {
            player.sendMessage(plugin.messages().chat("The observed player changed or went offline. Offend was not executed."));
            openMain(player);
            return;
        }
        BedrockForms.show(plugin, player, "Confirm Offend",
                "TARGET: " + target.getName() + "\nUUID: " + target.getUniqueId()
                        + "\n\nThis runs the existing /offend workflow and changes the player's Layer 2 status.",
                List.of(
                        new BedrockForms.Action("⚠ CONFIRM OFFEND", () -> {
                            if (!canUse(player) || !player.hasPermission("thatsaban.offend")) return;
                            Player current = manager.currentTarget(player);
                            if (current == null || !current.getUniqueId().equals(targetId)) {
                                player.sendMessage(plugin.messages().chat("The observed player changed or went offline. Offend was not executed."));
                                openMain(player);
                                return;
                            }
                            Bukkit.dispatchCommand(player, "offend " + current.getName());
                            openMain(player);
                        }),
                        new BedrockForms.Action("Cancel", () -> openMain(player))
                ));
    }

    private boolean canUse(Player player) {
        if (!player.hasPermission("thatsaban.spectator") || !manager.isObserving(player)) {
            player.sendMessage(plugin.messages().chat("You must have thatsaban.spectator and an active admin observation."));
            return false;
        }
        return true;
    }
}
