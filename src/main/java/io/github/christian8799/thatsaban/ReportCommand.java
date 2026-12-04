package io.github.christian8799.thatsaban;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Locale;

final class ReportCommand {
    private static final String PERMISSION = "thatsaban.report";

    private ReportCommand() {
    }

    static void register(ThatsABan plugin, ReportManager reports, PlayerGuiSettings guiSettings) {
        PlayerReportGui gui = new PlayerReportGui(plugin, reports, guiSettings);
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
                event.registrar().register(
                        Commands.literal("report")
                                .requires(source -> source.getSender().hasPermission(PERMISSION))
                                .executes(context -> {
                                    CommandSender sender = context.getSource().getSender();
                                    if (sender instanceof Player player) {
                                        gui.open(player);
                                    } else {
                                        sender.sendMessage(plugin.messages().chat(Component.text("Only players can open the report menu.",
                                                NamedTextColor.RED)));
                                    }
                                    return Command.SINGLE_SUCCESS;
                                })
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .suggests((context, builder) -> {
                                            String prefix = builder.getRemaining().toLowerCase(Locale.ROOT);
                                            Bukkit.getOnlinePlayers().stream()
                                                    .filter(player -> !(context.getSource().getSender() instanceof Player reporter)
                                                            || !reporter.getUniqueId().equals(player.getUniqueId()))
                                                    .map(Player::getName)
                                                    .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
                                                    .sorted(String.CASE_INSENSITIVE_ORDER)
                                                    .forEach(builder::suggest);
                                            return builder.buildFuture();
                                        })
                                        .then(Commands.argument("Message", StringArgumentType.greedyString())
                                                .executes(context -> {
                                                    CommandSender sender = context.getSource().getSender();
                                                    if (!(sender instanceof Player reporter)) {
                                                        sender.sendMessage(plugin.messages().chat(Component.text("Only players can submit reports.",
                                                                NamedTextColor.RED)));
                                                        return Command.SINGLE_SUCCESS;
                                                    }
                                                    Player target = Bukkit.getPlayerExact(
                                                            StringArgumentType.getString(context, "player"));
                                                    if (target == null) {
                                                        reporter.sendMessage(plugin.messages().chat(Component.text("That player is not online.",
                                                                NamedTextColor.RED)));
                                                    } else {
                                                        reports.submit(reporter, target,
                                                                StringArgumentType.getString(context, "Message").trim());
                                                    }
                                                    return Command.SINGLE_SUCCESS;
                                                })
                                        )
                                )
                                .build(),
                        "Open the player report menu"
                )
        );
    }
}
