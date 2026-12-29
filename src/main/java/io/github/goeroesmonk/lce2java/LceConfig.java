package io.github.goeroesmonk.lce2java;

import net.raphimc.viaproxy.util.logging.Logger;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * plugins/lce2java/config.yml
 */
public final class LceConfig {

    /** key, default, comment */
    private static final String[][] OPTIONS = {
            {"lce-bind", "0.0.0.0:25565", "Address and port LCE Revelations clients connect to."},
            {"proxy-address", "auto", "Where the plugin reaches ViaProxy's own Java listener. auto = ViaProxy's bind address\n"
                    + "(on this machine). The Java server is the one set as ViaProxy's server address."},
            {"max-players", "8", "Max players shown to LCE clients (LCE supports up to 8 per game, Revelations more)."},
            {"world-size", "320", "Width of the world in chunks the LCE client is told (320 = large world, the maximum).\n"
                    + "LCE clients can't go further than half of it from 0,0 (2560 blocks for 320)."},
            {"recenter", "true", "Move the LCE world along when you get near its edge. false = LCE coordinates are the Java coordinates,\n"
                    + "but you only see the world within half of world-size from 0,0."},
            {"trust-players", "true", "Tell LCE clients they may build, mine, use doors and containers (the Java server decides anyway)."},
            {"skins", "true", "Show Java players' skins to LCE clients (downloaded from textures.minecraft.net, converted to 64x32)."},
            {"skin-lookup", "true", "When the server sends no skin (offline mode), look the player name up at Mojang to find one."},
            {"item-colors", "true", "Show colours in item names and lore as LCE HTML colours. false = plain text (use it if LCE clients crash on coloured items)."},
            {"lan-announce", "true", "Show the proxy in the Join Game list of LCE clients on the same local network (UDP broadcast once a second).\nIt does nothing for clients on other networks."},
            {"lan-name", "ViaProxy LCE", "Name shown in that list (32 characters at most)."},
            {"lan-port", "25569", "UDP port LCE clients listen on for those announcements."},
            {"max-shown-players", "7", "Most other players an LCE client is shown at once; the rest stay invisible to it. Raise it if the client copes\n(busy lobbies with dozens of players have crashed it)."},
            {"debug", "false", "Log every packet."},
    };

    private final Map<String, String> v = new LinkedHashMap<>();

    public LceConfig(final File dataFolder) {
        for (String[] o : OPTIONS) v.put(o[0], o[1]);
        final File yml = new File(dataFolder, "config.yml");
        if (yml.isFile()) {
            try {
                for (String line : Files.readAllLines(yml.toPath(), StandardCharsets.UTF_8)) {
                    line = line.strip();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    final int colon = line.indexOf(':');
                    if (colon <= 0) continue;
                    final String key = line.substring(0, colon).strip();
                    String val = line.substring(colon + 1).strip();
                    if (val.length() >= 2 && (val.startsWith("\"") && val.endsWith("\"") || val.startsWith("'") && val.endsWith("'"))) {
                        val = val.substring(1, val.length() - 1);
                    }
                    if (v.containsKey(key)) v.put(key, val);
                }
            } catch (Exception e) {
                Logger.LOGGER.warn("lce2java: could not read " + yml + ": " + e);
            }
        }
        final StringBuilder out = new StringBuilder("# lce2java: LCE Revelations clients on ViaProxy. Restart ViaProxy after changing this file.\n");
        for (String[] o : OPTIONS) {
            out.append('\n');
            for (String c : o[2].split("\n")) out.append("# ").append(c).append('\n');
            out.append(o[0]).append(": \"").append(v.get(o[0])).append("\"\n");
        }
        try {
            dataFolder.mkdirs();
            Files.writeString(yml.toPath(), out.toString(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            Logger.LOGGER.warn("lce2java: could not write " + yml + ": " + e);
        }
    }

    public String lceBind() {
        return v.get("lce-bind");
    }

    public String proxyAddress() {
        return v.get("proxy-address");
    }

    public int maxPlayers() {
        return intValue("max-players", 8, 1, 255);
    }

    public int worldSize() {
        return intValue("world-size", 320, 54, 320);
    }

    public boolean recenter() {
        return Boolean.parseBoolean(v.get("recenter"));
    }

    public boolean trustPlayers() {
        return Boolean.parseBoolean(v.get("trust-players"));
    }

    public boolean skins() {
        return Boolean.parseBoolean(v.get("skins"));
    }

    public boolean skinLookup() {
        return skins() && Boolean.parseBoolean(v.get("skin-lookup"));
    }

    public boolean itemColors() {
        return Boolean.parseBoolean(v.get("item-colors"));
    }

    public boolean lanAnnounce() {
        return Boolean.parseBoolean(v.get("lan-announce"));
    }

    public String lanName() {
        return v.get("lan-name");
    }

    public int lanPort() {
        return intValue("lan-port", 25569, 1, 65535);
    }

    public int maxShownPlayers() {
        return intValue("max-shown-players", 7, 0, 1000);
    }

    public boolean debug() {
        return Boolean.parseBoolean(v.get("debug"));
    }

    private int intValue(final String key, final int def, final int min, final int max) {
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(v.get(key).trim())));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** host:port, [v6]:port or just a port. */
    public static java.net.InetSocketAddress parse(final String s, final int defPort) {
        final String t = s.trim();
        if (t.startsWith("[")) {
            final int end = t.indexOf(']');
            final String host = t.substring(1, end);
            final int port = end + 2 <= t.length() && t.charAt(end + 1) == ':' ? Integer.parseInt(t.substring(end + 2)) : defPort;
            return new java.net.InetSocketAddress(host, port);
        }
        final int colon = t.lastIndexOf(':');
        if (colon < 0) {
            if (t.chars().allMatch(Character::isDigit)) return new java.net.InetSocketAddress(Integer.parseInt(t));
            return new java.net.InetSocketAddress(t, defPort);
        }
        return new java.net.InetSocketAddress(t.substring(0, colon), Integer.parseInt(t.substring(colon + 1)));
    }

}
