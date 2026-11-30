package io.github.goeroesmonk.lce2java.data;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Map;

/**
 * Java 1.7 chat JSON -> plain text with § color codes (what the LCE client shows).
 */
public final class ChatText {

    private static final Map<String, String> COLORS = Map.ofEntries(
            Map.entry("black", "0"), Map.entry("dark_blue", "1"), Map.entry("dark_green", "2"), Map.entry("dark_aqua", "3"),
            Map.entry("dark_red", "4"), Map.entry("dark_purple", "5"), Map.entry("gold", "6"), Map.entry("gray", "7"),
            Map.entry("dark_gray", "8"), Map.entry("blue", "9"), Map.entry("green", "a"), Map.entry("aqua", "b"),
            Map.entry("red", "c"), Map.entry("light_purple", "d"), Map.entry("yellow", "e"), Map.entry("white", "f")
    );

    /** The translation keys servers send most (en_US). */
    private static final Map<String, String> LANG = Map.ofEntries(
            Map.entry("chat.type.text", "<%s> %s"),
            Map.entry("chat.type.emote", "* %s %s"),
            Map.entry("chat.type.announcement", "[%s] %s"),
            Map.entry("chat.type.admin", "[%s: %s]"),
            Map.entry("chat.type.achievement", "%s has just earned the achievement %s"),
            Map.entry("multiplayer.player.joined", "%s joined the game"),
            Map.entry("multiplayer.player.left", "%s left the game"),
            Map.entry("commands.generic.notFound", "Unknown command. Try /help for a list of commands"),
            Map.entry("commands.generic.permission", "You do not have permission to use this command"),
            Map.entry("death.attack.player", "%s was slain by %s"),
            Map.entry("death.attack.mob", "%s was slain by %s"),
            Map.entry("death.attack.arrow", "%s was shot by %s"),
            Map.entry("death.attack.explosion.player", "%s was blown up by %s"),
            Map.entry("death.attack.explosion", "%s blew up"),
            Map.entry("death.attack.fall", "%s hit the ground too hard"),
            Map.entry("death.fell.accident.generic", "%s fell from a high place"),
            Map.entry("death.attack.lava", "%s tried to swim in lava"),
            Map.entry("death.attack.inFire", "%s went up in flames"),
            Map.entry("death.attack.onFire", "%s burned to death"),
            Map.entry("death.attack.drown", "%s drowned"),
            Map.entry("death.attack.starve", "%s starved to death"),
            Map.entry("death.attack.cactus", "%s was pricked to death"),
            Map.entry("death.attack.outOfWorld", "%s fell out of the world"),
            Map.entry("death.attack.generic", "%s died"),
            Map.entry("death.attack.magic", "%s was killed by magic"),
            Map.entry("death.attack.inWall", "%s suffocated in a wall"),
            Map.entry("death.attack.wither", "%s withered away"),
            Map.entry("death.attack.anvil", "%s was squashed by a falling anvil"),
            Map.entry("death.attack.fallingBlock", "%s was squashed by a falling block"),
            Map.entry("death.attack.thrown", "%s was pummeled by %s"),
            Map.entry("death.attack.indirectMagic", "%s was killed by %s using magic"),
            Map.entry("death.attack.fireball", "%s was fireballed by %s"),
            Map.entry("tile.bed.noSleep", "You can only sleep at night"),
            Map.entry("tile.bed.occupied", "This bed is occupied"),
            Map.entry("tile.bed.notSafe", "You may not rest now, there are monsters nearby"),
            Map.entry("tile.bed.notValid", "Your home bed was missing or obstructed"),
            Map.entry("disconnect.kicked", "Kicked from the game"),
            Map.entry("disconnect.genericReason", "%s"),
            Map.entry("disconnect.timeout", "Timed out")
    );

    private ChatText() {
    }

    public static String toLegacy(final String json) {
        try {
            final StringBuilder sb = new StringBuilder();
            append(JsonParser.parseString(json), sb, "");
            return sb.toString();
        } catch (Exception e) {
            return json;
        }
    }

    private static void append(final JsonElement e, final StringBuilder sb, String format) {
        if (e == null || e.isJsonNull()) return;
        if (e.isJsonPrimitive()) {
            sb.append(format).append(e.getAsString());
            return;
        }
        if (e.isJsonArray()) {
            for (JsonElement c : e.getAsJsonArray()) append(c, sb, format);
            return;
        }
        final JsonObject o = e.getAsJsonObject();
        format = format(o, format);
        if (o.has("text")) {
            sb.append(format).append(o.get("text").getAsString());
        } else if (o.has("translate")) {
            final String key = o.get("translate").getAsString();
            final JsonArray with = o.has("with") && o.get("with").isJsonArray() ? o.getAsJsonArray("with") : new JsonArray();
            final String pattern = LANG.getOrDefault(key, with.size() == 0 ? key : key + " %s".repeat(with.size()));
            int arg = 0, i = 0;
            while (i < pattern.length()) {
                final int p = pattern.indexOf('%', i);
                if (p < 0 || p + 1 >= pattern.length()) {
                    sb.append(format).append(pattern, i, pattern.length());
                    break;
                }
                sb.append(format).append(pattern, i, p);
                int next = p + 2;
                int idx = arg;
                // %1$s style
                if (Character.isDigit(pattern.charAt(p + 1)) && p + 3 < pattern.length() && pattern.charAt(p + 2) == '$') {
                    idx = pattern.charAt(p + 1) - '1';
                    next = p + 4;
                } else {
                    arg++;
                }
                if (idx >= 0 && idx < with.size()) append(with.get(idx), sb, format);
                i = next;
            }
        }
        if (o.has("extra") && o.get("extra").isJsonArray()) {
            for (JsonElement c : o.getAsJsonArray("extra")) append(c, sb, format);
        }
    }

    private static String format(final JsonObject o, String format) {
        if (o.has("color")) {
            final String c = COLORS.get(o.get("color").getAsString());
            if (c != null) format = "§" + c;
        }
        if (isTrue(o, "bold")) format += "§l";
        if (isTrue(o, "italic")) format += "§o";
        if (isTrue(o, "underlined")) format += "§n";
        if (isTrue(o, "strikethrough")) format += "§m";
        return format;
    }

    private static boolean isTrue(final JsonObject o, final String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsBoolean();
    }

}
