package io.github.christian8799.thatsaban;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/** Optional Cumulus bridge. Floodgate/Geyser types are accessed reflectively. */
final class BedrockForms {
    private BedrockForms() {}

    record Action(String label, Runnable callback) {}

    static boolean isBedrock(Plugin plugin, Player player) {
        Object api = api(plugin);
        if (api == null) return false;
        try {
            Method check;
            try {
                check = api.getClass().getMethod("isFloodgatePlayer", UUID.class);
            } catch (NoSuchMethodException ignored) {
                check = api.getClass().getMethod("isBedrockPlayer", UUID.class);
            }
            return Boolean.TRUE.equals(check.invoke(api, player.getUniqueId()));
        } catch (ReflectiveOperationException | LinkageError ex) {
            plugin.getLogger().fine("Could not detect Bedrock client: " + ex.getClass().getSimpleName());
            return false;
        }
    }

    static void show(Plugin plugin, Player player, String title, String content, List<Action> actions) {
        Object api = api(plugin);
        if (api == null) {
            player.sendMessage("Bedrock forms are unavailable. Please contact an administrator.");
            return;
        }
        try {
            ClassLoader loader = api.getClass().getClassLoader();
            Class<?> simpleForm = Class.forName("org.geysermc.cumulus.form.SimpleForm", true, loader);
            Object builder = simpleForm.getMethod("builder").invoke(null);
            builder.getClass().getMethod("title", String.class).invoke(builder, title);
            builder.getClass().getMethod("content", String.class).invoke(builder, content);
            Method button = builder.getClass().getMethod("button", String.class, Consumer.class);
            for (Action action : actions) {
                Consumer<Object> callback = ignored ->
                        Bukkit.getScheduler().runTask(plugin, action.callback());
                button.invoke(builder, action.label(), callback);
            }

            Method send = null;
            for (Method method : api.getClass().getMethods()) {
                if (method.getName().equals("sendForm") && method.getParameterCount() == 2
                        && method.getParameterTypes()[0] == UUID.class
                        && method.getParameterTypes()[1].isInstance(builder)) {
                    send = method;
                    break;
                }
            }
            if (send == null) throw new NoSuchMethodException("sendForm(UUID, FormBuilder)");
            Object result = send.invoke(api, player.getUniqueId(), builder);
            if (Boolean.FALSE.equals(result)) {
                player.sendMessage("The Bedrock form could not be sent. Please try again.");
            }
        } catch (ReflectiveOperationException | LinkageError ex) {
            plugin.getLogger().warning("Could not open Bedrock form for " + player.getUniqueId()
                    + ": " + ex.getClass().getSimpleName()
                    + (ex.getMessage() == null ? "" : " - " + ex.getMessage()));
            player.sendMessage("The Bedrock form could not be opened. Please try again.");
        }
    }

    private static Object api(Plugin plugin) {
        try {
            if (plugin.getServer().getPluginManager().isPluginEnabled("floodgate")) {
                Class<?> type = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
                return type.getMethod("getInstance").invoke(null);
            }
            if (plugin.getServer().getPluginManager().isPluginEnabled("Geyser-Spigot")
                    || plugin.getServer().getPluginManager().isPluginEnabled("Geyser")) {
                Class<?> type = Class.forName("org.geysermc.geyser.api.GeyserApi");
                return type.getMethod("api").invoke(null);
            }
        } catch (ReflectiveOperationException | LinkageError ex) {
            plugin.getLogger().fine("Bedrock forms integration unavailable: " + ex.getClass().getSimpleName());
        }
        return null;
    }
}
