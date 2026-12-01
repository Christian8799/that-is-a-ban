package io.github.christian8799.thatsaban;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.Arrays;

/**
 * Shared visual style for all That'sABan inventory menus.
 *
 * Keeps the legacy color formatting used by menu text while explicitly
 * disabling Minecraft's default italic styling on every custom item name
 * and lore line.
 */
final class MenuUi {
    private static final LegacyComponentSerializer LEGACY =
            LegacyComponentSerializer.legacySection();

    private MenuUi() {
    }

    static Component title(String text) {
        return Component.text(text, NamedTextColor.DARK_AQUA)
                .decoration(TextDecoration.ITALIC, false);
    }

    static ItemStack item(Material material, String name, String... loreLines) {
        ItemStack stack = new ItemStack(material);
        style(stack.getItemMeta(), name, loreLines);
        ItemMeta meta = stack.getItemMeta();
        style(meta, name, loreLines);
        stack.setItemMeta(meta);
        return stack;
    }

    static void style(ItemMeta meta, String name, String... loreLines) {
        meta.displayName(noItalic(name));
        if (loreLines.length > 0) {
            meta.lore(Arrays.stream(loreLines).map(MenuUi::noItalic).toList());
        } else {
            meta.lore(null);
        }
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
    }

    static void fill(Inventory inventory) {
        ItemStack filler = item(Material.GRAY_STAINED_GLASS_PANE, " ");
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            inventory.setItem(slot, filler.clone());
        }
    }

    private static Component noItalic(String legacyText) {
        return LEGACY.deserialize(legacyText == null ? "" : legacyText)
                .decoration(TextDecoration.ITALIC, false);
    }
}
