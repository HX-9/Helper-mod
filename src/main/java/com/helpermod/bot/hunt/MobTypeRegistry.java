package com.helpermod.bot.hunt;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Shared registry & resolver for entity/mob IDs via BuiltInRegistries.ENTITY_TYPE.
 * Supports canonical Minecraft entity IDs and English category presets (animals / hostile / nether).
 */
public final class MobTypeRegistry {

    private static final List<String> ANIMAL_PRESET = List.of(
        "minecraft:cow",
        "minecraft:mooshroom",
        "minecraft:sheep",
        "minecraft:pig",
        "minecraft:chicken",
        "minecraft:rabbit"
    );

    private static final List<String> HOSTILE_PRESET = List.of(
        "minecraft:zombie",
        "minecraft:husk",
        "minecraft:drowned",
        "minecraft:skeleton",
        "minecraft:stray",
        "minecraft:bogged",
        "minecraft:creeper",
        "minecraft:spider",
        "minecraft:cave_spider",
        "minecraft:enderman",
        "minecraft:witch",
        "minecraft:slime",
        "minecraft:pillager",
        "minecraft:vindicator",
        "minecraft:phantom"
    );

    private static final List<String> NETHER_PRESET = List.of(
        "minecraft:blaze",
        "minecraft:wither_skeleton",
        "minecraft:magma_cube",
        "minecraft:ghast",
        "minecraft:hoglin",
        "minecraft:piglin"
    );

    private static final Map<String, List<String>> LOOT_TO_MOBS = buildLootToMobMap();

    private static Map<String, List<String>> buildLootToMobMap() {
        Map<String, List<String>> map = new LinkedHashMap<>();
        map.put("minecraft:leather", List.of("minecraft:cow", "minecraft:mooshroom"));
        map.put("minecraft:beef", List.of("minecraft:cow", "minecraft:mooshroom"));
        map.put("minecraft:cooked_beef", List.of("minecraft:cow", "minecraft:mooshroom"));
        map.put("minecraft:porkchop", List.of("minecraft:pig", "minecraft:hoglin"));
        map.put("minecraft:cooked_porkchop", List.of("minecraft:pig", "minecraft:hoglin"));
        map.put("minecraft:mutton", List.of("minecraft:sheep"));
        map.put("minecraft:cooked_mutton", List.of("minecraft:sheep"));
        map.put("minecraft:white_wool", List.of("minecraft:sheep"));
        map.put("minecraft:chicken", List.of("minecraft:chicken"));
        map.put("minecraft:cooked_chicken", List.of("minecraft:chicken"));
        map.put("minecraft:feather", List.of("minecraft:chicken"));
        map.put("minecraft:rabbit", List.of("minecraft:rabbit"));
        map.put("minecraft:rabbit_hide", List.of("minecraft:rabbit"));
        map.put("minecraft:rabbit_foot", List.of("minecraft:rabbit"));
        map.put("minecraft:ender_pearl", List.of("minecraft:enderman"));
        map.put("minecraft:gunpowder", List.of("minecraft:creeper", "minecraft:ghast", "minecraft:witch"));
        map.put("minecraft:bone", List.of("minecraft:skeleton", "minecraft:stray", "minecraft:bogged"));
        map.put("minecraft:arrow", List.of("minecraft:skeleton", "minecraft:stray", "minecraft:bogged"));
        map.put("minecraft:string", List.of("minecraft:spider", "minecraft:cave_spider"));
        map.put("minecraft:spider_eye", List.of("minecraft:spider", "minecraft:cave_spider"));
        map.put("minecraft:rotten_flesh", List.of("minecraft:zombie", "minecraft:husk", "minecraft:drowned"));
        map.put("minecraft:blaze_rod", List.of("minecraft:blaze"));
        map.put("minecraft:slime_ball", List.of("minecraft:slime"));
        map.put("minecraft:magma_cream", List.of("minecraft:magma_cube"));
        map.put("minecraft:phantom_membrane", List.of("minecraft:phantom"));
        map.put("minecraft:ghast_tear", List.of("minecraft:ghast"));
        map.put("minecraft:wither_skeleton_skull", List.of("minecraft:wither_skeleton"));
        map.put("minecraft:ink_sac", List.of("minecraft:squid"));
        map.put("minecraft:glow_ink_sac", List.of("minecraft:glow_squid"));
        map.put("minecraft:prismarine_shard", List.of("minecraft:guardian"));
        map.put("minecraft:prismarine_crystals", List.of("minecraft:guardian"));
        map.put("minecraft:shulker_shell", List.of("minecraft:shulker"));
        map.put("minecraft:emerald", List.of("minecraft:vindicator", "minecraft:evoker"));
        map.put("minecraft:gold_nugget", List.of("minecraft:zombified_piglin"));
        return Collections.unmodifiableMap(map);
    }

    public static String normalizeLootItemId(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) return null;
        String trimmed = rawInput.trim().toLowerCase(Locale.ROOT);
        if (trimmed.equals("wool")) {
            trimmed = "minecraft:white_wool";
        }
        String withNamespace = trimmed.contains(":") ? trimmed : "minecraft:" + trimmed;
        Identifier id = Identifier.tryParse(withNamespace);
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) {
            return null;
        }
        return id.toString();
    }

    public static List<String> resolveMobsForLootItem(String canonicalItemId) {
        if (canonicalItemId == null || canonicalItemId.isBlank()) {
            return Collections.emptyList();
        }
        List<String> mapped = LOOT_TO_MOBS.get(canonicalItemId.toLowerCase(Locale.ROOT));
        if (mapped == null) {
            return Collections.emptyList();
        }
        return filterRegistered(mapped);
    }

    public static List<String> getLootGoalSuggestions() {
        List<String> list = new ArrayList<>();
        for (String key : LOOT_TO_MOBS.keySet()) {
            list.add(key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key);
        }
        return list;
    }

    private MobTypeRegistry() {}

    public static boolean isValidMobTargetType(EntityType<?> type) {
        if (type == null) return false;
        Identifier key = EntityType.getKey(type);
        String keyStr = key != null ? key.toString() : "";
        if ("minecraft:player".equals(keyStr) || "minecraft:armor_stand".equals(keyStr)) {
            return false;
        }
        if (type.getCategory() != MobCategory.MISC) {
            return true;
        }
        return "minecraft:iron_golem".equals(keyStr)
            || "minecraft:snow_golem".equals(keyStr)
            || "minecraft:villager".equals(keyStr)
            || "minecraft:wandering_trader".equals(keyStr);
    }

    public static String normalizeSingleMobId(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) return null;
        String trimmed = rawInput.trim().toLowerCase(Locale.ROOT);
        String withNamespace = trimmed.contains(":") ? trimmed : "minecraft:" + trimmed;
        Identifier id = Identifier.tryParse(withNamespace);
        if (id == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(id)) {
            return null;
        }
        EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getValue(id);
        return isValidMobTargetType(type) ? id.toString() : null;
    }

    public static List<String> expandPresetOrSingle(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            return Collections.emptyList();
        }
        String key = rawInput.trim().toLowerCase(Locale.ROOT);
        if (key.equals("animals") || key.equals("passive")) {
            return filterRegistered(ANIMAL_PRESET);
        }
        if (key.equals("hostile") || key.equals("monsters")) {
            return filterRegistered(HOSTILE_PRESET);
        }
        if (key.equals("nether")) {
            return filterRegistered(NETHER_PRESET);
        }
        String single = normalizeSingleMobId(rawInput);
        return single != null ? List.of(single) : Collections.emptyList();
    }

    private static List<String> filterRegistered(List<String> candidates) {
        List<String> result = new ArrayList<>();
        for (String candidate : candidates) {
            String normalized = normalizeSingleMobId(candidate);
            if (normalized != null) {
                result.add(normalized);
            }
        }
        return result;
    }

    public static String getCanonicalMobId(Entity entity) {
        if (entity == null) return null;
        Identifier key = EntityType.getKey(entity.getType());
        return key != null ? key.toString() : null;
    }

    public static boolean isNightMonsterId(String canonicalId) {
        if (canonicalId == null) return false;
        Identifier id = Identifier.tryParse(canonicalId);
        if (id == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(id)) return false;
        EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getValue(id);
        return type.getCategory() == MobCategory.MONSTER;
    }

    /**
     * Format canonical entity ID strictly in English (never localized to Arabic).
     */
    public static String getDisplayName(String canonicalId) {
        if (canonicalId == null || canonicalId.isBlank()) return "unknown";
        String shortId = canonicalId.startsWith("minecraft:")
            ? canonicalId.substring("minecraft:".length())
            : canonicalId;
        String path = canonicalId.contains(":")
            ? canonicalId.substring(canonicalId.indexOf(':') + 1)
            : canonicalId;

        String[] parts = path.split("_");
        StringBuilder title = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (title.length() > 0) title.append(' ');
            title.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        if (title.isEmpty()) {
            return shortId;
        }
        return title + " (" + shortId + ")";
    }

    public static List<String> getAllSuggestionTokens() {
        List<String> list = new ArrayList<>();
        list.add("animals");
        list.add("hostile");
        list.add("nether");
        for (Identifier id : BuiltInRegistries.ENTITY_TYPE.keySet()) {
            EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getValue(id);
            if (isValidMobTargetType(type)) {
                list.add("minecraft".equals(id.getNamespace()) ? id.getPath() : id.toString());
            }
        }
        return list;
    }

    public static List<String> getAllSingleMobSuggestionTokens() {
        List<String> list = new ArrayList<>();
        for (Identifier id : BuiltInRegistries.ENTITY_TYPE.keySet()) {
            EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getValue(id);
            if (isValidMobTargetType(type)) {
                list.add("minecraft".equals(id.getNamespace()) ? id.getPath() : id.toString());
            }
        }
        return list;
    }
}
