# lce2java

A [ViaProxy](https://github.com/ViaVersion/ViaProxy) plugin that lets **Minecraft Legacy Console Edition (LCE)
Revelations** clients join **Java Edition** servers. It is the reverse of [java2lce](https://github.com/Goeroesmonk/java2lce).

> Early version: it has not been tested against a live LCE client yet. Expect bugs. See [Known issues](#known-issues).

## Install

1. Build it (`./gradlew build`, jar in `build/libs/`) or download it from Releases.
2. Put it into ViaProxy's `plugins` folder (ViaProxy 3.4.0 or newer).
3. In ViaProxy, set **Server Address** to the Java server and **Server Version** to its version (or auto detect).
4. Start ViaProxy. The plugin then listens for LCE clients on port `25565` (see `lce-bind` in the config).
5. In the LCE Revelations client, join the machine running ViaProxy.

The Java server must be in **offline mode**, or ViaProxy needs an account set up (Auth Method), because LCE players have
no Java account. Your Java name is your LCE name with only `A-Z a-z 0-9 _` kept (max 16 characters).

## Config

`plugins/lce2java/config.yml`:

| Option | Default | Meaning |
|---|---|---|
| `lce-bind` | `0.0.0.0:25565` | Where LCE clients connect. Change the port if a Java server already uses 25565 on this machine. |
| `proxy-address` | `auto` | How the plugin reaches ViaProxy's Java listener. `auto` = ViaProxy's bind address. |
| `max-players` | `8` | Max players shown to LCE clients. |
| `world-size` | `320` | World width in chunks the LCE client is told (320 = largest LCE world). |
| `trust-players` | `true` | Tell LCE clients they may build / mine / use doors and containers (the Java server still decides). |
| `skins` | `true` | Show Java players' skins on LCE clients. |
| `skin-lookup` | `true` | If the server sends no skin (offline mode), look the player name up at Mojang. |
| `debug` | `false` | Log every packet. |

## Endless worlds (beyond the LCE world size)

LCE worlds are at most 320 × 320 chunks around 0,0, and the client can't load anything outside that. To get around this,
the plugin moves the world under you: it keeps an **offset** between Java and LCE coordinates, so the LCE client always
plays near its own 0,0.

- When you join, the LCE world is centered on your Java position, so far-away spawns work.
- When you get near the LCE edge (about 150 chunks out), the plugin **re-centers**: it moves all entities along and
  teleports you to the same spot in the new frame. The 5x5 chunks around you are sent again right away, the rest of
  the cached chunks follow nearest-first, 6 per tick, and the old copies are removed after that. So there is no big
  freeze, just chunks further away popping back in over a few seconds.
- Every coordinate going in either direction is translated: blocks, entities, sounds, signs, tile entities (including
  their NBT), digging, placing, etc.
- The Nether is only 40 chunks wide on LCE (the client forces nether scale 8 on 320-chunk worlds), so it re-centers
  more often. The End is as big as the overworld on the LCE client.

Set `recenter: "false"` in the config to turn re-centering off. LCE coordinates are then the Java coordinates, and you
only see the world within half of `world-size` from 0,0 (2560 blocks at 320).

The coordinates the LCE client shows are relative to the current center, not real Java coordinates. Type **`/cords`**
(or `/coords`) in chat to see your real Java coordinates.

## Crafting

The LCE crafting menu only sends a recipe number. The plugin has LCE's recipe list (`recipes.txt`, generated from LCE's
`Recipes.cpp` in the same order), looks up the pattern, moves the ingredients from your inventory into the Java crafting
grid (2x2 in your inventory, 3x3 at a crafting table) and shift-clicks the result. So the Java server does the actual
crafting. If you're missing an ingredient, or the recipe needs a crafting table, you get a chat message and your
inventory is refreshed. Fireworks can't be crafted from the menu.

The clicks are sent the way a real client would send them, so anticheats like Grim don't flag them: they go out right
before your next movement packets (spread over two ticks: grid clicks first, the result shift-click one tick later).
Clicking while sprinting or sneaking isn't allowed, so the plugin waits up to a second for you to stop. If you don't, it
pauses sprint / sneak itself (one change per tick, which is what Grim allows) and turns it back on after the craft.

## How it works

ViaProxy only accepts Java 1.7+ clients, so the plugin works like this:

```
LCE client  ⇄  lce2java (acts as LCE server, Java 1.7.10 client)  ⇄  ViaProxy  ⇄  any Java server
```

Java 1.7.10 is the Java version closest to LCE's 1.6.4-based protocol (same block ids, chunk sections, metadata and items).

- **Transport:** after accepting the connection the plugin sends one byte (the client's "small id"). Then both sides send
  frames of `[u32 big-endian length][bytes]`, which together form the packet stream.
- **Login:** client `PreLogin` → plugin `PreLogin` → client `Login` → the plugin logs into ViaProxy with your name, and on the
  Java `JoinGame` it sends the LCE `Login` response.
- **Translated:**
  - chunks: 1.7 sections → LCE full-chunk block regions (RLE + zlib, LCE's own nibble layout); chunk unloads → chunk visibility
  - Java entity ids → short LCE ids (1..2047, so 11-bit fields work); rotations in move packets → LCE relative rotations
  - NBT gzip ↔ raw, strings UTF-8 ↔ UTF-16, chat JSON → § text, sound names → LCE sound ids
  - blocks / items that LCE doesn't have (1.7 woods, packed ice, double plants, …) → the closest LCE block
  - kicks: the reason is shown in chat before the LCE "kicked" screen
  - skins: every Java skin gets an LCE "UGC" skin id; the LCE client asks for `ugcskinXXXXXXXX.png` and the plugin
    answers with the skin from textures.minecraft.net, cut down to 64x32. On offline-mode servers the skin is looked up
    by player name at Mojang (`skin-lookup`)
  - attribute modifiers (sprint, Speed / Slowness / Strength / Weakness / Health Boost potions): Java modifier UUIDs →
    LCE's fixed modifier ids (unknown ones are sent as anonymous modifiers, so the value still counts)

This project contains no Minecraft source code.

## Known issues

- Crafting with a non-empty crafting grid or an item on your cursor can go wrong (the grid should be empty, which it
  always is in the LCE menu).
- Skins: Java skins are shown in the old 64x32 layout (no second layer on arms, legs and body; slim arms look
  4 pixels wide). Java players can't see LCE players' skins (Java needs Mojang-signed skins).
- Tab list / player list is empty. Particles are not shown.
- Not tested live yet. Turn on `debug` and open an issue with the log if something breaks.

## License

GPL-3.0, same as ViaProxy.

## Automatic updates

Put `lce2java-updater.jar` (from the `latest` release) in ViaProxy's `plugins` folder. At startup and every 10 minutes it
downloads the newest build, and if it differs it replaces `lce2java*.jar` and restarts ViaProxy, dropping connected players.
Under systemd or Docker set `restart: "exit"` in `plugins/lce2java-updater/config.yml` and let the service restart it.

The updater works on Linux. Windows locks loaded jars, so there it only logs that it could not replace the plugin.

## Credits

Some fixes come from reading how other projects solve the same problems:

- [DeveloperExotic/LegacyCrossPlay](https://github.com/DeveloperExotic/LegacyCrossPlay) (GPL-3.0): the LAN announcement packet layout,
  the furnace property order and the villager trade packet.
- [NyunuBit/ViaProxyTweaks](https://github.com/NyunuBit/ViaProxyTweaks) (`via-proxy-lce-bridge`): the ViaProxy plugin that bundles LegacyCrossPlay,
  which led us to it.
