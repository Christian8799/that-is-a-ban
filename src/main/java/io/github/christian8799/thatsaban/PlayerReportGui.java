package io.github.christian8799.thatsaban;

import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.input.TextDialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Player-facing report submission flow with Java V1, Java V2 and native Bedrock renderers. */
final class PlayerReportGui implements Listener {
    private static final int PAGE_SIZE = 36;
    private static final int DIALOG_PAGE_SIZE = 8;
    private static final String DIALOG_PREFIX = "thatsaban:player-report/";

    private final ThatsABan plugin;
    private final ReportManager reports;
    private final PlayerGuiSettings guiSettings;
    private final Map<UUID, UUID> pendingChatReasons = new ConcurrentHashMap<>();

    PlayerReportGui(ThatsABan plugin, ReportManager reports, PlayerGuiSettings guiSettings) {
        this.plugin = plugin;
        this.reports = reports;
        this.guiSettings = guiSettings;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    void open(Player player) {
        if (!canReport(player)) return;
        if (BedrockForms.isBedrock(plugin, player)) {
            openBedrockPlayers(player, 0);
        } else if (guiSettings.shouldUseV2(player)) {
            openDialogPlayers(player, 0);
        } else {
            openInventoryPlayers(player, 0);
        }
    }

    private boolean canReport(Player player) {
        if (!player.hasPermission("thatsaban.report")) {
            player.sendMessage(plugin.messages().chat(Component.text("You do not have permission to report players.")));
            return false;
        }
        if (!plugin.getConfig().getBoolean("reports.enabled", true)) {
            player.sendMessage(plugin.messages().chat(Component.text("The report system is currently disabled.")));
            return false;
        }
        if (Bukkit.getOnlinePlayers().stream().noneMatch(target -> !target.getUniqueId().equals(player.getUniqueId()))) {
            player.sendMessage(plugin.messages().chat(Component.text("There are no other players online to report.")));
            return false;
        }
        return true;
    }

    private List<? extends Player> candidates(Player reporter) {
        return Bukkit.getOnlinePlayers().stream()
                .filter(target -> !target.getUniqueId().equals(reporter.getUniqueId()))
                .sorted(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    // Java V1: inventory player picker, followed by a one-message chat prompt.
    private void openInventoryPlayers(Player player, int requestedPage) {
        if (!canReport(player)) return;
        List<? extends Player> online = candidates(player);
        int pages = Math.max(1, (online.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(0, Math.min(requestedPage, pages - 1));
        ReportPickerHolder holder = new ReportPickerHolder(page);
        Inventory inventory = Bukkit.createInventory(holder, 54,
                MenuUi.title("REPORT PLAYER · " + (page + 1) + "/" + pages));
        holder.inventory = inventory;
        MenuUi.fill(inventory);
        inventory.setItem(4, MenuUi.item(Material.WRITABLE_BOOK, "§6§lReport a player",
                "§7Select the player you want to report.",
                "§7You will enter a reason in chat next."));
        int start = page * PAGE_SIZE;
        int end = Math.min(online.size(), start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            Player target = online.get(i);
            int slot = 9 + (i - start);
            holder.targets.put(slot, target.getUniqueId());
            ItemStack head = MenuUi.item(Material.PLAYER_HEAD, "§e" + target.getName(),
                    "§7Click to report this player.");
            inventory.setItem(slot, head);
        }
        if (page > 0) inventory.setItem(45, MenuUi.item(Material.ARROW, "§ePrevious page"));
        inventory.setItem(49, MenuUi.item(Material.PAPER, "§fPage " + (page + 1) + "/" + pages));
        if (page + 1 < pages) inventory.setItem(53, MenuUi.item(Material.SPECTRAL_ARROW, "§eNext page"));
        player.openInventory(inventory);
    }

    @EventHandler
    public void onPickerClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof ReportPickerHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player reporter)
                || event.getClickedInventory() != event.getView().getTopInventory()) return;
        int slot = event.getRawSlot();
        UUID targetId = holder.targets.get(slot);
        if (targetId != null) {
            beginChatReason(reporter, targetId);
        } else if (slot == 45 && holder.page > 0) {
            openInventoryPlayers(reporter, holder.page - 1);
        } else if (slot == 53) {
            openInventoryPlayers(reporter, holder.page + 1);
        }
    }

    @EventHandler
    public void onPickerDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof ReportPickerHolder) {
            event.setCancelled(true);
        }
    }

    private void beginChatReason(Player reporter, UUID targetId) {
        Player target = Bukkit.getPlayer(targetId);
        if (!canReport(reporter) || target == null || !target.isOnline()) {
            reporter.sendMessage(plugin.messages().chat(Component.text("That player is no longer online. Please choose again.")));
            openInventoryPlayers(reporter, 0);
            return;
        }
        pendingChatReasons.put(reporter.getUniqueId(), targetId);
        reporter.closeInventory();
        reporter.sendMessage(plugin.messages().chat(Component.text("Enter the report reason in chat. Type cancel to abort.",
                net.kyori.adventure.text.format.NamedTextColor.YELLOW)));
    }

    @EventHandler
    public void onReasonChat(AsyncChatEvent event) {
        UUID targetId = pendingChatReasons.remove(event.getPlayer().getUniqueId());
        if (targetId == null) return;
        event.setCancelled(true);
        String reason = PlainTextComponentSerializer.plainText().serialize(event.message());
        Player reporter = event.getPlayer();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!reporter.isOnline()) return;
            if (reason.equalsIgnoreCase("cancel")) {
                reporter.sendMessage(plugin.messages().chat(Component.text("Report cancelled.")));
                return;
            }
            submit(reporter, targetId, reason);
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        pendingChatReasons.remove(event.getPlayer().getUniqueId());
    }

    // Java V2: native Paper Dialog player selection and text input.
    private void openDialogPlayers(Player player, int requestedPage) {
        if (!canReport(player)) return;
        List<? extends Player> online = candidates(player);
        int pages = Math.max(1, (online.size() + DIALOG_PAGE_SIZE - 1) / DIALOG_PAGE_SIZE);
        int page = Math.max(0, Math.min(requestedPage, pages - 1));
        List<ActionButton> actions = new ArrayList<>();
        int start = page * DIALOG_PAGE_SIZE;
        int end = Math.min(online.size(), start + DIALOG_PAGE_SIZE);
        for (int i = start; i < end; i++) {
            Player target = online.get(i);
            actions.add(dialogButton(target.getName(), "Select this player",
                    DIALOG_PREFIX + "select/" + target.getUniqueId()));
        }
        if (page > 0) actions.add(dialogButton("Previous page", "Show the previous players",
                DIALOG_PREFIX + "page/" + (page - 1)));
        if (page + 1 < pages) actions.add(dialogButton("Next page", "Show the next players",
                DIALOG_PREFIX + "page/" + (page + 1)));
        Dialog dialog = Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(Component.text("Report a player"))
                        .canCloseWithEscape(true)
                        .body(List.of(DialogBody.plainMessage(Component.text(
                                "Select the player you want to report. Page " + (page + 1) + " of " + pages + "."))))
                        .build())
                .type(DialogType.multiAction(actions,
                        ActionButton.builder(Component.text("Close")).build(), 2)));
        player.showDialog(dialog);
    }

    private void openDialogReason(Player player, UUID targetId) {
        Player target = Bukkit.getPlayer(targetId);
        if (!canReport(player) || target == null || !target.isOnline()) {
            player.sendMessage(plugin.messages().chat(Component.text("That player is no longer online.")));
            openDialogPlayers(player, 0);
            return;
        }
        int maxLength = maxReasonLength();
        TextDialogInput reason = DialogInput.text("reason", Component.text("Reason"))
                .width(300).maxLength(maxLength)
                .multiline(TextDialogInput.MultilineOptions.create(4, 100))
                .build();
        ActionButton submit = ActionButton.builder(Component.text("Submit report"))
                .action(DialogAction.customClick(Key.key(DIALOG_PREFIX + "submit/" + targetId), null))
                .build();
        ActionButton cancel = ActionButton.builder(Component.text("Cancel")).build();
        Dialog dialog = Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(Component.text("Report " + target.getName()))
                        .canCloseWithEscape(true)
                        .body(List.of(DialogBody.plainMessage(Component.text(
                                "Describe what happened. Keep the report factual."))))
                        .inputs(List.of(reason))
                        .build())
                .type(DialogType.confirmation(submit, cancel)));
        player.showDialog(dialog);
    }

    @EventHandler
    public void onDialogClick(PlayerCustomClickEvent event) {
        String key = event.getIdentifier().asString();
        if (!key.startsWith(DIALOG_PREFIX)) return;
        if (!(event.getCommonConnection() instanceof PlayerGameConnection connection)) return;
        Player player = connection.getPlayer();
        String[] parts = key.substring(DIALOG_PREFIX.length()).split("/", 2);
        if (parts.length != 2) return;
        if (parts[0].equals("page")) {
            try { openDialogPlayers(player, Integer.parseInt(parts[1])); }
            catch (NumberFormatException ignored) { openDialogPlayers(player, 0); }
        } else if (parts[0].equals("select")) {
            try { openDialogReason(player, UUID.fromString(parts[1])); }
            catch (IllegalArgumentException ignored) { openDialogPlayers(player, 0); }
        } else if (parts[0].equals("submit")) {
            try {
                UUID targetId = UUID.fromString(parts[1]);
                DialogResponseView response = event.getDialogResponseView();
                String reason = response == null ? null : response.getText("reason");
                if (reason == null) {
                    player.sendMessage(plugin.messages().chat(Component.text("The report reason could not be read. Please try again.")));
                    openDialogReason(player, targetId);
                } else {
                    submit(player, targetId, reason);
                }
            } catch (IllegalArgumentException ignored) {
                player.sendMessage(plugin.messages().chat(Component.text("Invalid report target.")));
            }
        }
    }

    private ActionButton dialogButton(String label, String tooltip, String key) {
        return ActionButton.builder(Component.text(label)).tooltip(Component.text(tooltip))
                .action(DialogAction.customClick(Key.key(key), null)).build();
    }

    // Bedrock: native SimpleForm player picker followed by a native CustomForm text field.
    private void openBedrockPlayers(Player player, int requestedPage) {
        if (!canReport(player)) return;
        List<? extends Player> online = candidates(player);
        int pageSize = 6;
        int pages = Math.max(1, (online.size() + pageSize - 1) / pageSize);
        int page = Math.max(0, Math.min(requestedPage, pages - 1));
        List<BedrockForms.Action> actions = new ArrayList<>();
        int start = page * pageSize;
        int end = Math.min(online.size(), start + pageSize);
        for (int i = start; i < end; i++) {
            Player target = online.get(i);
            UUID targetId = target.getUniqueId();
            actions.add(new BedrockForms.Action("Report " + target.getName(),
                    () -> openBedrockReason(player, targetId)));
        }
        if (page > 0) actions.add(new BedrockForms.Action("Previous page", () -> openBedrockPlayers(player, page - 1)));
        if (page + 1 < pages) actions.add(new BedrockForms.Action("Next page", () -> openBedrockPlayers(player, page + 1)));
        BedrockForms.show(plugin, player, "Report a player",
                "Select the player you want to report. Page " + (page + 1) + " of " + pages + ".", actions);
    }

    private void openBedrockReason(Player player, UUID targetId) {
        Player target = Bukkit.getPlayer(targetId);
        if (!canReport(player) || target == null || !target.isOnline()) {
            player.sendMessage(plugin.messages().chat(Component.text("That player is no longer online. Please choose again.")));
            openBedrockPlayers(player, 0);
            return;
        }
        BedrockForms.showTextInput(plugin, player, "Report " + target.getName(),
                "Describe what happened. Keep the report factual.",
                "Report reason", "Enter the reason here...",
                reason -> submit(player, targetId, reason));
    }

    private void submit(Player reporter, UUID targetId, String reason) {
        if (!canReport(reporter)) return;
        Player target = Bukkit.getPlayer(targetId);
        if (target == null || !target.isOnline()) {
            reporter.sendMessage(plugin.messages().chat(Component.text("That player is no longer online. Your report was not submitted.")));
            return;
        }
        reports.submit(reporter, target, reason == null ? "" : reason.trim());
    }

    private int maxReasonLength() {
        return Math.max(1, Math.min(1000, plugin.getConfig().getInt("reports.max-reason-length", 200)));
    }

    private static final class ReportPickerHolder implements InventoryHolder {
        private final int page;
        private final Map<Integer, UUID> targets = new HashMap<>();
        private Inventory inventory;

        private ReportPickerHolder(int page) {
            this.page = page;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }
}
