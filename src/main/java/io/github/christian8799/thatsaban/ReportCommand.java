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

    static void register(ThatsABan plugin, ReportManager reports) {
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
                event.registrar().register(
                        Commands.literal("report")
                                .requires(source -> source.getSender().hasPermission(PERMISSION))
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .suggests((context, builder) -> {
                                            CommandSender sender = context.getSource().getSender();
                                            if (!sender.hasPermission(PERMISSION)) {
                                                return builder.buildFuture();
                                            }

                                            String prefix = builder.getRemaining().toLowerCase(Locale.ROOT);
                                            Bukkit.getOnlinePlayers().stream()
                                                    .filter(player -> !(sender instanceof Player reporter)
                                                            || !reporter.getUniqueId().equals(player.getUniqueId()))
                                                    .map(Player::getName)
                                                    .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
                                                    .sorted(String.CASE_INSENSITIVE_ORDER)
                                                    .forEach(builder::suggest);
                                            return builder.buildFuture();
                                        })
                                        .then(Commands.argument("Message", StringArgumentType.greedyString())
                                                .executes(context -> {
                                                    submit(
                                                            context.getSource().getSender(),
                                                            StringArgumentType.getString(context, "player"),
                                                            StringArgumentType.getString(context, "Message"),
                                                            reports
                                                    );
                                                    return Command.SINGLE_SUCCESS;
                                                })
                                        )
                                )
                                .build(),
                        "Report a player and save a replay clip"
                )
        );
    }

    private static void submit(CommandSender sender, String targetName, String reason, ReportManager reports) {
        if (!(sender instanceof Player reporter)) {
            sender.sendMessage(Component.text("Only players can use this command.", NamedTextColor.RED));
            return;
        }
        if (!reporter.hasPermission(PERMISSION)) {
            reporter.sendMessage(Component.text("You do not have permission to do that.", NamedTextColor.RED));
            return;
        }

        Player target = Bukkit.getPlayerExact(targetName);
        if (target == null) {
            reporter.sendMessage(Component.text("That player is not online.", NamedTextColor.RED));
            return;
        }

        reports.submit(reporter, target, reason.trim());
    }
}
