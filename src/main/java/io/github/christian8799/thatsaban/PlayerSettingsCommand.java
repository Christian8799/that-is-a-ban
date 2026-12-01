package io.github.christian8799.thatsaban;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

final class PlayerSettingsCommand implements CommandExecutor {
    private final PlayerGuiSettings settings;

    PlayerSettingsCommand(PlayerGuiSettings settings) {
        this.settings = settings;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("This command can only be used in-game.");
            return true;
        }
        settings.open(player);
        return true;
    }
}
