package dev.whoami.util;

import org.bukkit.ChatColor;

public final class TextUtil {

    private TextUtil() {}

    /**
     * Translate {@code &} color codes to Minecraft §-codes.
     */
    public static String colorize(String text) {
        if (text == null) return "";
        return ChatColor.translateAlternateColorCodes('&', text);
    }

    /**
     * Strip all color codes from a string.
     */
    public static String strip(String text) {
        return ChatColor.stripColor(colorize(text));
    }
}
