package io.github.christian8799.thatsaban;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.format.NamedTextColor;

import java.util.Locale;

final class Messages {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private final ThatsABan plugin;

    Messages(ThatsABan plugin) {
        this.plugin = plugin;
    }

    /** Selected language, falling back to English for unsupported values. */
    String language() {
        String configured = plugin.getConfig().getString("language", "en");
        String language = configured == null ? "en" : configured.toLowerCase(Locale.ROOT);
        return language.equals("de") ? "de" : "en";
    }

    /** Message with the shared prefix and semantic styling (for chat). */
    Component get(String key, TagResolver... resolvers) {
        return chat(MM.deserialize(raw(key), resolvers));
    }

    /** Adds the configured ThatsABan prefix to a component message. */
    Component chat(Component message) {
        String prefix = plugin.getConfig().getString("messages." + language() + ".prefix",
                plugin.getConfig().getString("messages.en.prefix", "<red>that's a ban</red> <dark_gray>»</dark_gray> "));
        return MM.deserialize(prefix).append(message.colorIfAbsent(NamedTextColor.GRAY));
    }

    /** Adds the shared prefix and a neutral base color to plain chat text. */
    Component chat(String message) {
        return chat(Component.text(message, NamedTextColor.GRAY));
    }

    /** Message without prefix (e.g. kick reason). */
    Component plain(String key, TagResolver... resolvers) {
        return MM.deserialize(raw(key), resolvers);
    }

    /** Plain localized text for commands and log output. */
    String text(String key) {
        return plugin.getConfig().getString("messages." + language() + "." + key,
                plugin.getConfig().getString("messages.en." + key, key));
    }

    private String raw(String key) {
        return text(key);
    }
}
