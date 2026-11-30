package io.github.goeroesmonk.lce2java.data;

import java.util.HashMap;
import java.util.Map;

/**
 * LCE plays sounds by index into its sound list (eSOUND_TYPE). Java 1.7 sound name -> that index.
 * (List from java2lce.)
 */
public final class LceSounds {

    private static final String[] NAMES = {
            "mob.chicken", "mob.chickenhurt", "mob.chickenplop", "mob.cow", "mob.cowhurt", "mob.pig", "mob.pigdeath", "mob.sheep",
            "mob.wolf.growl", "mob.wolf.whine", "mob.wolf.panting", "mob.wolf.bark", "mob.wolf.hurt", "mob.wolf.death", "mob.wolf.shake",
            "mob.blaze.breathe", "mob.blaze.hit", "mob.blaze.death", "mob.ghast.moan", "mob.ghast.scream", "mob.ghast.death",
            "mob.ghast.fireball", "mob.ghast.charge", "mob.endermen.idle", "mob.endermen.hit", "mob.endermen.death", "mob.endermen.portal",
            "mob.zombiepig.zpig", "mob.zombiepig.zpighurt", "mob.zombiepig.zpigdeath", "mob.zombiepig.zpigangry", "mob.silverfish.say",
            "mob.silverfish.hit", "mob.silverfish.kill", "mob.silverfish.step", "mob.skeleton", "mob.skeletonhurt", "mob.spider",
            "mob.spiderdeath", "mob.slime", "mob.slimeattack", "mob.creeper", "mob.creeperdeath", "mob.zombie", "mob.zombiehurt",
            "mob.zombiedeath", "mob.zombie.wood", "mob.zombie.woodbreak", "mob.zombie.metal", "mob.magmacube.big", "mob.magmacube.small",
            "mob.cat.purr", "mob.cat.purreow", "mob.cat.meow", "mob.cat.hit", "random.bow", "random.bowhit", "random.explode", "random.fizz",
            "random.pop", "random.fuse", "random.drink", "random.eat", "random.burp", "random.splash", "random.click", "random.glass",
            "random.orb", "random.break", "random.chestopen", "random.chestclosed", "random.door_open", "random.door_close",
            "ambient.weather.rain", "ambient.weather.thunder", "ambient.cave.cave", "ambient.cave.cave2", "portal.portal", "portal.trigger",
            "portal.travel", "fire.ignite", "fire.fire", "damage.hurtflesh", "damage.fallsmall", "damage.fallbig", "note.harp", "note.bd",
            "note.snare", "note.hat", "note.bassattack", "tile.piston.in", "tile.piston.out", "liquid.water", "liquid.lavapop", "liquid.lava",
            "step.stone", "step.wood", "step.gravel", "step.grass", "step.metal", "step.cloth", "step.sand", "mob.enderdragon.end",
            "mob.enderdragon.growl", "mob.enderdragon.hit", "mob.enderdragon.wings", "mob.irongolem.throw", "mob.irongolem.hit",
            "mob.irongolem.death", "mob.irongolem.walk", "damage.thorns", "random.anvil_break", "random.anvil_land", "random.anvil_use",
            "mob.villager.haggle", "mob.villager.idle", "mob.villager.hit", "mob.villager.death", "mob.villager.yes", "mob.villager.no",
            "mob.zombie.infect", "mob.zombie.unfect", "mob.zombie.remedy", "step.snow", "step.ladder", "dig.cloth", "dig.grass",
            "dig.gravel", "dig.sand", "dig.snow", "dig.stone", "dig.wood", "fireworks.launch", "fireworks.blast", "fireworks.blast_far",
            "fireworks.largeBlast", "fireworks.largeBlast_far", "fireworks.twinkle", "fireworks.twinkle_far", "mob.bat.idle", "mob.bat.hurt",
            "mob.bat.death", "mob.bat.takeoff", "mob.wither.spawn", "mob.wither.idle", "mob.wither.hurt", "mob.wither.death",
            "mob.wither.shoot", "mob.cow.step", "mob.chicken.step", "mob.pig.step", "mob.enderman.stare", "mob.enderman.scream",
            "mob.sheep.shear", "mob.sheep.step", "mob.skeleton.death", "mob.skeleton.step", "mob.spider.step", "mob.wolf.step",
            "mob.zombie.step", "liquid.swim", "mob.horse.land", "mob.horse.armor", "mob.horse.leather", "mob.horse.zombie.death",
            "mob.horse.skeleton.death", "mob.horse.donkey.death", "mob.horse.death", "mob.horse.zombie.hit", "mob.horse.skeleton.hit",
            "mob.horse.donkey.hit", "mob.horse.hit", "mob.horse.zombie.idle", "mob.horse.skeleton.idle", "mob.horse.donkey.idle",
            "mob.horse.idle", "mob.horse.donkey.angry", "mob.horse.angry", "mob.horse.gallop", "mob.horse.breathe", "mob.horse.wood",
            "mob.horse.soft", "mob.horse.jump", "mob.witch.idle", "mob.witch.hurt", "mob.witch.death", "mob.slime.big", "mob.slime.small",
            "eating", "random.levelup", "fire.new_ignite"
    };

    private static final Map<String, String> RENAMED = Map.ofEntries(
            Map.entry("mob.chicken", "mob.chicken.say"),
            Map.entry("mob.chickenhurt", "mob.chicken.hurt"),
            Map.entry("mob.chickenplop", "mob.chicken.plop"),
            Map.entry("mob.cow", "mob.cow.say"),
            Map.entry("mob.cowhurt", "mob.cow.hurt"),
            Map.entry("mob.pig", "mob.pig.say"),
            Map.entry("mob.pigdeath", "mob.pig.death"),
            Map.entry("mob.sheep", "mob.sheep.say"),
            Map.entry("mob.skeleton", "mob.skeleton.say"),
            Map.entry("mob.skeletonhurt", "mob.skeleton.hurt"),
            Map.entry("mob.spider", "mob.spider.say"),
            Map.entry("mob.spiderdeath", "mob.spider.death"),
            Map.entry("mob.slime", "mob.slime.big"),
            Map.entry("mob.slimeattack", "mob.slime.attack"),
            Map.entry("mob.creeper", "mob.creeper.say"),
            Map.entry("mob.creeperdeath", "mob.creeper.death"),
            Map.entry("mob.zombie", "mob.zombie.say"),
            Map.entry("mob.zombiehurt", "mob.zombie.hurt"),
            Map.entry("mob.zombiedeath", "mob.zombie.death"),
            Map.entry("damage.hurtflesh", "damage.hit"),
            Map.entry("ambient.cave.cave2", "ambient.cave.cave"),
            Map.entry("mob.enderman.stare", "mob.endermen.stare"),
            Map.entry("mob.enderman.scream", "mob.endermen.scream"),
            Map.entry("eating", "random.eat"),
            Map.entry("fire.new_ignite", "fire.ignite")
    );

    private static final Map<String, Integer> IDS = new HashMap<>();

    static {
        for (int i = 0; i < NAMES.length; i++) {
            IDS.putIfAbsent(NAMES[i], i);
            IDS.putIfAbsent(RENAMED.getOrDefault(NAMES[i], NAMES[i]), i);
        }
        alias("game.player.hurt", "damage.hit");
        alias("game.neutral.hurt", "damage.hit");
        alias("game.hostile.hurt", "damage.hit");
        alias("game.player.die", "damage.hit");
        alias("game.neutral.die", "damage.hit");
        alias("game.hostile.die", "damage.hit");
        alias("game.player.hurt.fall.big", "damage.fallbig");
        alias("game.neutral.hurt.fall.big", "damage.fallbig");
        alias("game.hostile.hurt.fall.big", "damage.fallbig");
        alias("game.player.hurt.fall.small", "damage.fallsmall");
        alias("game.neutral.hurt.fall.small", "damage.fallsmall");
        alias("game.hostile.hurt.fall.small", "damage.fallsmall");
        alias("game.player.swim", "liquid.swim");
        alias("game.neutral.swim", "liquid.swim");
        alias("game.hostile.swim", "liquid.swim");
        alias("game.player.swim.splash", "random.splash");
        alias("game.neutral.swim.splash", "random.splash");
        alias("game.hostile.swim.splash", "random.splash");
        alias("game.tnt.primed", "random.fuse");
        alias("creeper.primed", "random.fuse");
        alias("mob.slime.attack", "mob.slimeattack");
        alias("dig.glass", "random.glass");
        alias("step.wood", "step.wood");
    }

    private static void alias(final String name, final String target) {
        final Integer id = IDS.get(target);
        if (id != null) IDS.putIfAbsent(name, id);
    }

    private LceSounds() {
    }

    /** @return the LCE sound index, or -1 if LCE has no such sound */
    public static int id(final String javaName) {
        Integer id = IDS.get(javaName);
        if (id == null) {
            // numbered variants (mob.cow.say1, step.stone3, ...)
            final String base = javaName.replaceAll("\\d+$", "");
            id = IDS.get(base);
        }
        return id == null ? -1 : id;
    }

}
