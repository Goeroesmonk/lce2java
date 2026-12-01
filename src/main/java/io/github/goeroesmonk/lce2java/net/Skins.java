package io.github.goeroesmonk.lce2java.net;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.raphimc.viaproxy.util.logging.Logger;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Java skins for LCE clients (shared by all sessions).
 * <p>
 * LCE players carry a skin id. A "UGC" skin id makes the LCE client ask the server for {@code ugcskinXXXXXXXX.png}
 * (TexturePacket / TextureAndGeometryPacket) and the server answers with the PNG. We give every Java skin URL its own
 * UGC id, download the skin, and convert it to the 64x32 layout LCE knows.
 */
final class Skins {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    private static final Map<String, Integer> IDS = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger NEXT = new java.util.concurrent.atomic.AtomicInteger(1);
    private static final Map<String, String> URL_BY_TEXTURE = new ConcurrentHashMap<>();
    private static final Map<String, CompletableFuture<byte[]>> PNGS = new ConcurrentHashMap<>();
    private static final Map<String, CompletableFuture<String>> BY_NAME = new ConcurrentHashMap<>();

    /** Cached PNGs / name lookups before the cache is emptied. */
    private static final int MAX_CACHED = 1024;

    private Skins() {
    }

    /** LCE texture name for a Java skin URL (stable for the lifetime of the proxy). */
    static String textureName(final String url) {
        final int n = IDS.computeIfAbsent(url, u -> NEXT.getAndIncrement());
        final String name = String.format(Locale.ROOT, "ugcskin%08X.png", (n << 5) & 0x7FFFFFE0);
        URL_BY_TEXTURE.putIfAbsent(name, url);
        return name;
    }

    /** LCE skin id (UGC bitmask) for one of our texture names. */
    static int skinId(final String textureName) {
        return Integer.parseInt(textureName.substring(7, 15), 16);
    }

    /** The converted PNG for one of our texture names, or null if the name isn't ours. */
    static CompletableFuture<byte[]> png(final String textureName) {
        final String url = URL_BY_TEXTURE.get(textureName);
        if (url == null) return null;
        if (PNGS.size() > MAX_CACHED) PNGS.clear(); // keep memory bounded on long-running proxies (re-downloads on demand)
        return PNGS.computeIfAbsent(url, u -> get(u).thenApply(Skins::toLce).whenComplete((r, e) -> {
            if (e != null) {
                Logger.LOGGER.warn("[lce2java] could not load skin " + u + ": " + e);
                PNGS.remove(u); // try again next time
            }
        }));
    }

    /** Skin URL from the base64 "textures" property of a Java game profile, or null. */
    static String urlFromProperty(final String base64) {
        try {
            final JsonObject o = JsonParser.parseString(new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8)).getAsJsonObject();
            final JsonObject skin = o.getAsJsonObject("textures").getAsJsonObject("SKIN");
            if (skin == null) return null;
            String url = skin.get("url").getAsString();
            if (url.startsWith("http://textures.minecraft.net/")) url = "https" + url.substring(4);
            return url;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Offline-mode servers send no skins: look the name up at Mojang (cached; null result = no such account). */
    static CompletableFuture<String> urlForName(final String name) {
        if (BY_NAME.size() > MAX_CACHED) BY_NAME.clear();
        final String key = name.toLowerCase(Locale.ROOT);
        return BY_NAME.computeIfAbsent(key, n ->
                get("https://api.mojang.com/users/profiles/minecraft/" + n).thenCompose(body -> {
                    if (body.length == 0) return CompletableFuture.completedFuture(null);
                    final String id = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject().get("id").getAsString();
                    return get("https://sessionserver.mojang.com/session/minecraft/profile/" + id).thenApply(p -> {
                        for (var prop : JsonParser.parseString(new String(p, StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonArray("properties")) {
                            final JsonObject po = prop.getAsJsonObject();
                            if (po.get("name").getAsString().equals("textures")) return urlFromProperty(po.get("value").getAsString());
                        }
                        return null;
                    });
                }).exceptionally(e -> {
                    Logger.LOGGER.warn("[lce2java] skin lookup for " + n + " failed: " + e);
                    CompletableFuture.runAsync(() -> BY_NAME.remove(n)); // don't remember a temporary failure (rate limit, timeout) forever
                    return null;
                }));
    }

    private static CompletableFuture<byte[]> get(final String url) {
        final HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("User-Agent", "lce2java").GET().build();
        return HTTP.sendAsync(req, HttpResponse.BodyHandlers.ofByteArray()).thenApply(r -> {
            if (r.statusCode() == 204 || r.statusCode() == 404) return new byte[0];
            if (r.statusCode() != 200) throw new IllegalStateException("HTTP " + r.statusCode() + " for " + url);
            return r.body();
        });
    }

    /**
     * 64x64 (1.8+) or 64x32 Java skin -> 64x32 PNG. LCE only knows the old layout: its top half is the same, the bottom
     * half (left arm / leg and the second layer of body, arms and legs) is dropped.
     */
    static byte[] toLce(final byte[] png) {
        try {
            final BufferedImage in = ImageIO.read(new ByteArrayInputStream(png));
            if (in == null || in.getWidth() != 64 || (in.getHeight() != 32 && in.getHeight() != 64)) {
                throw new IllegalStateException("not a 64x32 / 64x64 skin");
            }
            final BufferedImage out = new BufferedImage(64, 32, BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < 32; y++) {
                for (int x = 0; x < 64; x++) out.setRGB(x, y, in.getRGB(x, y));
            }
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ImageIO.write(out, "png", bytes);
            if (bytes.size() > Short.MAX_VALUE) throw new IllegalStateException("skin PNG too big");
            return bytes.toByteArray();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

}
