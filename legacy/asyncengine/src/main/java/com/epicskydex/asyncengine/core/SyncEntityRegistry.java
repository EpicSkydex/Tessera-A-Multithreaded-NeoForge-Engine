package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;
import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class SyncEntityRegistry {

    private static final Set<String> SYNC_ENTITY_IDS =
        Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static final ConcurrentHashMap<String, Boolean> TYPE_CACHE =
        new ConcurrentHashMap<>();

    private static Path cacheFile = null;

    private static final String[] PATH_KEYWORDS = {
        "contraption",
        "carriage",
        "display_link",
    };

    private static final String[] DEFAULTS = {
        "minecraft:player",
        "minecraft:tnt",
        "minecraft:creeper",
        "minecraft:falling_block",
        "minecraft:end_crystal",
        "minecraft:primed_tnt",
        "minecraft:wither",
        "minecraft:ender_dragon",
        "create:superglue",
        "create:package",
    };

    public static void initialize(List<String> configEntries) {
        SYNC_ENTITY_IDS.clear();
        for (String def : DEFAULTS) SYNC_ENTITY_IDS.add(def);
        for (String entry : configEntries) {
            if (!entry.isBlank()) SYNC_ENTITY_IDS.add(entry.trim().toLowerCase());
        }
        Asyncengine.LOGGER.info(
            "[AsyncEngine|SyncEntities] {} explicit sync types. Full scan will run at server start.",
            SYNC_ENTITY_IDS.size()
        );
    }

    public static void scanAllTypes(MinecraftServer server) {
        cacheFile = server.getServerDirectory().resolve("config/asyncengine-sync-cache.txt");
        loadCache();

        int newTypes = 0;
        int syncCount = 0;

        for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
            ResourceLocation id = BuiltInRegistries.ENTITY_TYPE.getKey(type);
            if (id == null) continue;
            String key = id.toString();

            if (SYNC_ENTITY_IDS.contains(key)) {
                TYPE_CACHE.put(key, true);
                syncCount++;
                continue;
            }
            if (TYPE_CACHE.containsKey(key)) {
                if (Boolean.TRUE.equals(TYPE_CACHE.get(key))) syncCount++;
                continue;
            }

            newTypes++;
            boolean sync = evaluateType(id, type, server);
            TYPE_CACHE.put(key, sync);
            if (sync) {
                syncCount++;
                Asyncengine.LOGGER.info(
                    "[AsyncEngine|SyncEntities] Scanned sync: {}",
                    key
                );
            }
        }

        saveCache();

        Asyncengine.LOGGER.info(
            "[AsyncEngine|SyncEntities] Startup scan complete. " +
            "{} total types, {} sync, {} async, {} new this session.",
            TYPE_CACHE.size(), syncCount, TYPE_CACHE.size() - syncCount, newTypes
        );
    }

    private static boolean evaluateType(ResourceLocation id,
                                        EntityType<?> type,
                                        MinecraftServer server) {

        if (matchesPathKeyword(id)) return true;

        try {
            Level level = server.overworld();
            Entity testEntity = type.create(level);
            if (testEntity == null) return false;

            boolean hasBrain = false;
            if (testEntity instanceof LivingEntity living) {
                var brain = living.getBrain();
                hasBrain = brain != null && !brain.getMemories().isEmpty();
            }

            testEntity.discard();
            return hasBrain;

        } catch (Exception e) {

            Asyncengine.LOGGER.debug(
                "[AsyncEngine|SyncEntities] Could not test {}: {} — defaulting to async.",
                id, e.getMessage()
            );
            return false;
        }
    }

    public static boolean isSynchronized(Entity entity) {
        if (entity.isVehicle() || entity.isPassenger()) return true;
        if (entity instanceof net.minecraft.world.entity.item.ItemEntity) return true;
        if (entity instanceof net.minecraft.world.entity.projectile.Projectile) return true;
        if (entity instanceof net.minecraft.world.entity.vehicle.AbstractMinecart
            || entity instanceof net.minecraft.world.entity.vehicle.Boat) return true;

        ResourceLocation id = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        if (id == null) return false;
        String key = id.toString();

        if (SYNC_ENTITY_IDS.contains(key)) return true;

        Boolean cached = TYPE_CACHE.get(key);
        if (cached != null) return cached;

        boolean sync = matchesPathKeyword(id) || hasBrainRuntime(entity);
        TYPE_CACHE.put(key, sync);
        saveCache();
        if (sync) {
            Asyncengine.LOGGER.warn(
                "[AsyncEngine|SyncEntities] Late-discovered sync type: {}. " +
                "Was it registered after server start?", key
            );
        }
        return sync;
    }

    private static boolean matchesPathKeyword(ResourceLocation id) {
        String path = id.getPath();
        for (String kw : PATH_KEYWORDS) {
            if (path.contains(kw)) return true;
        }
        return false;
    }

    private static boolean hasBrainRuntime(Entity entity) {
        if (!(entity instanceof LivingEntity living)) return false;
        try {
            var brain = living.getBrain();
            return brain != null && !brain.getMemories().isEmpty();
        } catch (Exception e) {
            return true;
        }
    }

    private static void loadCache() {
        if (cacheFile == null || !Files.exists(cacheFile)) return;
        int loaded = 0;
        try (BufferedReader r = Files.newBufferedReader(cacheFile)) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.lastIndexOf('=');
                if (eq < 0) continue;
                String key = line.substring(0, eq);
                boolean val = Boolean.parseBoolean(line.substring(eq + 1));
                TYPE_CACHE.put(key, val);
                loaded++;
            }
        } catch (IOException e) {
            Asyncengine.LOGGER.warn(
                "[AsyncEngine|SyncEntities] Could not load cache: {}", e.getMessage()
            );
        }
        if (loaded > 0) {
            Asyncengine.LOGGER.info(
                "[AsyncEngine|SyncEntities] Loaded {} cached type decisions from disk.",
                loaded
            );
        }
    }

    public static void saveCache() {
        if (cacheFile == null) return;
        try {
            Files.createDirectories(cacheFile.getParent());
            try (BufferedWriter w = Files.newBufferedWriter(cacheFile)) {
                w.write("# AsyncEngine sync-entity cache — auto-generated, do not edit manually\n");
                w.write("# true = ticks on main thread, false = can tick on worker thread\n");
                List<String> keys = new ArrayList<>(TYPE_CACHE.keySet());
                Collections.sort(keys);
                for (String key : keys) {
                    w.write(key + "=" + TYPE_CACHE.get(key) + "\n");
                }
            }
        } catch (IOException e) {
            Asyncengine.LOGGER.warn(
                "[AsyncEngine|SyncEntities] Could not save cache: {}", e.getMessage()
            );
        }
    }

    public static boolean isSynchronized(String entityTypeId) {
        return SYNC_ENTITY_IDS.contains(entityTypeId.toLowerCase());
    }

    public static boolean add(String entityTypeId) {
        boolean added = SYNC_ENTITY_IDS.add(entityTypeId.toLowerCase());
        if (added) {
            TYPE_CACHE.put(entityTypeId.toLowerCase(), true);
            saveCache();
            Asyncengine.LOGGER.info("[AsyncEngine|SyncEntities] Added: {}", entityTypeId);
        }
        return added;
    }

    public static boolean remove(String entityTypeId) {
        boolean removed = SYNC_ENTITY_IDS.remove(entityTypeId.toLowerCase());
        if (removed) {
            TYPE_CACHE.put(entityTypeId.toLowerCase(), false);
            saveCache();
            Asyncengine.LOGGER.info("[AsyncEngine|SyncEntities] Removed: {}", entityTypeId);
        }
        return removed;
    }

    public static Set<String> getAll()  { return Collections.unmodifiableSet(SYNC_ENTITY_IDS); }
    public static int count()           { return SYNC_ENTITY_IDS.size(); }
    public static int cacheSize()       { return TYPE_CACHE.size(); }
}

