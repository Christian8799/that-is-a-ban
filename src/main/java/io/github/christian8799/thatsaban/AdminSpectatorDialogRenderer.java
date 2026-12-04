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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Dialog API V2 renderer for the protected admin spectator controls. */
final class AdminSpectatorDialogRenderer implements Listener {
    private static final int PAGE_SIZE = 8;

    private final ThatsABan plugin;
    private final AdminSpectatorManager manager;

    AdminSpectatorDialogRenderer(ThatsABan plugin, AdminSpectatorManager manager) {
        this.plugin = plugin;
        this.manager = manager;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    void openMain(Player player) {
        if (!canUse(player)) return;
        Player target = manager.currentTarget(player);
        List<DialogBody> body = new ArrayList<>();
        body.add(DialogBody.plainMessage(Component.text("Protected admin observation is active.",
                NamedTextColor.GREEN)));
        body.add(DialogBody.plainMessage(Component.text("Current target: "
                + (target == null ? "Unavailable" : target.getName()), NamedTextColor.AQUA)));

        List<ActionButton> actions = new ArrayList<>();
        actions.add(button("Quick teleport", "Choose another online player to observe",
                "thatsaban:spectator/players/0"));
        actions.add(button("Reports", "Open the staff report overview",
                "thatsaban:spectator/reports"));
        if (player.hasPermission("thatsaban.offend") && target != null) {
            actions.add(button("Offend", "Review the current target and confirm before acting",
                    "thatsaban:spectator/offend"));
        }
        show(player, "Admin Spectator", body, actions);
    }

    private void openPlayers(Player player, int requestedPage) {
        if (!canUse(player)) return;
        List<? extends Player> online = Bukkit.getOnlinePlayers().stream()
                .filter(target -> !target.getUniqueId().equals(player.getUniqueId()))
                .sorted(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER))
                .toList();
        int pages = Math.max(1, (online.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(0, Math.min(requestedPage, pages - 1));
        List<DialogBody> body = List.of(DialogBody.plainMessage(Component.text(
                online.size() + " other players online · Select a player to switch your observation target.",
                NamedTextColor.GRAY)));
        List<ActionButton> actions = new ArrayList<>();
        int start = page * PAGE_SIZE;
        int end = Math.min(online.size(), start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            Player target = online.get(i);
            actions.add(button(target.getName(), "Switch observation to " + target.getName(),
                    "thatsaban:spectator/select/" + target.getUniqueId()));
        }
        if (online.isEmpty()) {
            body = List.of(DialogBody.plainMessage(Component.text(
                    "There are no other players online.", NamedTextColor.GRAY)));
        }
        if (page > 0) actions.add(button("Previous page", "Show the previous page",
                "thatsaban:spectator/players/" + (page - 1)));
        if (page + 1 < pages) actions.add(button("Next page", "Show the next page",
                "thatsaban:spectator/players/" + (page + 1)));
        actions.add(button("Back", "Return to the admin spectator menu",
                "thatsaban:spectator/main"));
        show(player, "Player Selection · " + (page + 1) + "/" + pages, body, actions);
    }

    private void openOffendConfirmation(Player player) {
        if (!canUse(player)) return;
        if (!player.hasPermission("thatsaban.offend")) {
            player.sendMessage(plugin.messages().chat(Component.text("Missing permission: thatsaban.offend.", NamedTextColor.RED)));
            return;
        }
        Player target = manager.currentTarget(player);
        if (target == null) {
            player.sendMessage(plugin.messages().chat(Component.text("You are not currently spectating a player.", NamedTextColor.RED)));
            openMain(player);
            return;
        }
        List<DialogBody> body = List.of(
                DialogBody.plainMessage(Component.text("Target: " + target.getName(), NamedTextColor.YELLOW)),
                DialogBody.plainMessage(Component.text("UUID: " + target.getUniqueId(), NamedTextColor.GRAY)),
                DialogBody.plainMessage(Component.text(
                        "This will run the existing /offend workflow and change the player's Layer 2 status.",
                        NamedTextColor.RED)));
        List<ActionButton> actions = List.of(
                button("Confirm Offend", "Run /offend for " + target.getName(),
                        "thatsaban:spectator/confirm/" + target.getUniqueId()),
                button("Cancel", "Return without taking action", "thatsaban:spectator/main"));
        show(player, "Confirm Offend", body, actions);
    }

    private boolean canUse(Player player) {
        if (!player.hasPermission("thatsaban.spectator") || !manager.isObserving(player)) {
            player.sendMessage(plugin.messages().chat(Component.text(
                    "You must have thatsaban.spectator and an active admin observation.", NamedTextColor.RED)));
            return false;
        }
        return true;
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
        if (!key.startsWith("thatsaban:spectator/")) return;
        if (!(event.getCommonConnection() instanceof PlayerGameConnection connection)) return;
        Player player = connection.getPlayer();
        if (!canUse(player)) return;
        String action = key.substring("thatsaban:spectator/".length());

        if (action.equals("main")) {
            openMain(player);
        } else if (action.startsWith("players/")) {
            try { openPlayers(player, Integer.parseInt(action.substring("players/".length()))); }
            catch (NumberFormatException ignored) { openPlayers(player, 0); }
        } else if (action.equals("reports")) {
            Bukkit.dispatchCommand(player, "reports");
        } else if (action.equals("offend")) {
            openOffendConfirmation(player);
        } else if (action.startsWith("select/")) {
            try {
                UUID targetId = UUID.fromString(action.substring("select/".length()));
                Player target = Bukkit.getPlayer(targetId);
                if (target == null || target.getUniqueId().equals(player.getUniqueId())) {
                    player.sendMessage(plugin.messages().chat(Component.text("That player is no longer available.", NamedTextColor.RED)));
                    openPlayers(player, 0);
                } else if (manager.switchTarget(player, target)) {
                    player.sendMessage(plugin.messages().chat(Component.text("Now spectating: " + target.getName(), NamedTextColor.GREEN)));
                    openMain(player);
                } else {
                    player.sendMessage(plugin.messages().chat(Component.text("Could not switch spectator target.", NamedTextColor.RED)));
                    openPlayers(player, 0);
                }
            } catch (IllegalArgumentException ignored) {
                player.sendMessage(plugin.messages().chat(Component.text("Invalid player selection.", NamedTextColor.RED)));
            }
        } else if (action.startsWith("confirm/")) {
            if (!player.hasPermission("thatsaban.offend")) {
                player.sendMessage(plugin.messages().chat(Component.text("Missing permission: thatsaban.offend.", NamedTextColor.RED)));
                return;
            }
            try {
                UUID confirmedTarget = UUID.fromString(action.substring("confirm/".length()));
                Player currentTarget = manager.currentTarget(player);
                if (currentTarget == null || !currentTarget.getUniqueId().equals(confirmedTarget)) {
                    player.sendMessage(plugin.messages().chat(Component.text(
                            "The observed player changed or went offline. Offend was not executed.",
                            NamedTextColor.RED)));
                    openMain(player);
                    return;
                }
                Bukkit.dispatchCommand(player, "offend " + currentTarget.getName());
            } catch (IllegalArgumentException ignored) {
                player.sendMessage(plugin.messages().chat(Component.text("Invalid target. Offend was not executed.", NamedTextColor.RED)));
            }
        }
    }
}
