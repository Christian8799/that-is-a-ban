package io.github.christian8799.thatsaban;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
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
    private record ApiHandle(Object instance, Class<?> apiType) {}

    static boolean isBedrock(Plugin plugin, Player player) {
        ApiHandle handle = api(plugin);
        if (handle == null) return false;
        try {
            Method check;
            try {
                check = handle.apiType().getMethod("isFloodgatePlayer", UUID.class);
            } catch (NoSuchMethodException ignored) {
                check = handle.apiType().getMethod("isBedrockPlayer", UUID.class);
            }
            return Boolean.TRUE.equals(check.invoke(handle.instance(), player.getUniqueId()));
        } catch (ReflectiveOperationException | LinkageError ex) {
            plugin.getLogger().fine("Could not detect Bedrock client: " + ex.getClass().getSimpleName());
            return false;
        }
    }

    static void show(Plugin plugin, Player player, String title, String content, List<Action> actions) {
        ApiHandle handle = api(plugin);
        if (handle == null) {
            player.sendMessage(chat(plugin, "Bedrock forms are unavailable. Please contact an administrator."));
            return;
        }
        try {
            ClassLoader loader = handle.apiType().getClassLoader();
            Class<?> simpleForm = Class.forName("org.geysermc.cumulus.form.SimpleForm", true, loader);
            Class<?> simpleFormBuilder = Class.forName("org.geysermc.cumulus.form.SimpleForm$Builder", true, loader);
            Object builder = simpleForm.getMethod("builder").invoke(null);
            simpleFormBuilder.getMethod("title", String.class).invoke(builder, title);
            simpleFormBuilder.getMethod("content", String.class).invoke(builder, content);
            Method button = simpleFormBuilder.getMethod("button", String.class, Consumer.class);
            for (Action action : actions) {
                Consumer<Object> callback = ignored ->
                        Bukkit.getScheduler().runTask(plugin, action.callback());
                button.invoke(builder, action.label(), callback);
            }
            send(plugin, handle, player, builder);
        } catch (ReflectiveOperationException | LinkageError ex) {
            logFailure(plugin, player, ex);
        }
    }

    static void showTextInput(Plugin plugin, Player player, String title, String content,
                              String label, String placeholder, Consumer<String> callback) {
        ApiHandle handle = api(plugin);
        if (handle == null) {
            player.sendMessage(plugin.messages().chat("Bedrock forms are unavailable. Please contact an administrator."));
            return;
        }
        try {
            ClassLoader loader = handle.apiType().getClassLoader();
            Class<?> customForm = Class.forName("org.geysermc.cumulus.form.CustomForm", true, loader);
            Class<?> builderType = Class.forName("org.geysermc.cumulus.form.CustomForm$Builder", true, loader);
            Object builder = customForm.getMethod("builder").invoke(null);
            builderType.getMethod("title", String.class).invoke(builder, title);
            builderType.getMethod("label", String.class).invoke(builder, content);
            builderType.getMethod("input", String.class, String.class, String.class)
                    .invoke(builder, label, placeholder, "");
            Consumer<Object> resultHandler = response -> Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                    Class<?> responseType = Class.forName("org.geysermc.cumulus.response.CustomFormResponse", true, loader);
                    Object value = responseType.getMethod("asInput").invoke(response);
                    callback.accept(value instanceof String text ? text : "");
                } catch (ReflectiveOperationException ex) {
                    plugin.getLogger().warning("Could not read Bedrock report input: "
                            + ex.getClass().getSimpleName());
                    player.sendMessage(plugin.messages().chat("The report reason could not be read. Please try again."));
                }
            });
            builderType.getMethod("validResultHandler", Consumer.class).invoke(builder, resultHandler);
            send(handle, player, builder);
        } catch (ReflectiveOperationException | LinkageError ex) {
            logFailure(plugin, player, ex);
        }
    }

    private static void send(Plugin plugin, ApiHandle handle, Player player, Object builder) throws ReflectiveOperationException {
        Method send = null;
        for (Method method : handle.apiType().getMethods()) {
            if (method.getName().equals("sendForm") && method.getParameterCount() == 2
                    && method.getParameterTypes()[0] == UUID.class
                    && method.getParameterTypes()[1].isInstance(builder)) {
                send = method;
                break;
            }
        }
        if (send == null) throw new NoSuchMethodException("sendForm(UUID, FormBuilder)");
        Object result = send.invoke(handle.instance(), player.getUniqueId(), builder);
        if (Boolean.FALSE.equals(result)) {
            player.sendMessage(plugin.messages().chat("The Bedrock form could not be sent. Please try again."));
        }
    }

    private static void logFailure(Plugin plugin, Player player, Throwable ex) {
        plugin.getLogger().warning("Could not open Bedrock form for " + player.getUniqueId()
                + ": " + ex.getClass().getSimpleName()
                + (ex.getMessage() == null ? "" : " - " + ex.getMessage()));
        player.sendMessage(plugin.messages().chat("The Bedrock form could not be opened. Please try again."));
    }

    private static Component chat(Plugin plugin, String message) {
        if (plugin instanceof ThatsABan thatsABan) return thatsABan.messages().chat(message);
        return Component.text(message, NamedTextColor.GRAY);
    }

    private static ApiHandle api(Plugin plugin) {
        try {
            if (plugin.getServer().getPluginManager().isPluginEnabled("floodgate")) {
                Class<?> type = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
                Object instance = type.getMethod("getInstance").invoke(null);
                return instance == null ? null : new ApiHandle(instance, type);
            }
            if (plugin.getServer().getPluginManager().isPluginEnabled("Geyser-Spigot")
                    || plugin.getServer().getPluginManager().isPluginEnabled("Geyser")) {
                Class<?> type = Class.forName("org.geysermc.geyser.api.GeyserApi");
                Object instance = type.getMethod("api").invoke(null);
                return instance == null ? null : new ApiHandle(instance, type);
            }
        } catch (ReflectiveOperationException | LinkageError ex) {
            plugin.getLogger().fine("Bedrock forms integration unavailable: " + ex.getClass().getSimpleName());
        }
        return null;
    }
}
