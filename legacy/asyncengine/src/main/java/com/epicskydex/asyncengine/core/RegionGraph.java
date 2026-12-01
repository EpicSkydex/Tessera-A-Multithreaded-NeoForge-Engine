package com.epicskydex.asyncengine.core;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;

import java.util.*;

public class RegionGraph {

    public static final int DEFAULT_MERGE_RADIUS = 2;

    public record PartitionResult(
        List<List<Entity>> regions,
        Map<Entity, Integer> entityToRegionId
    ) {}

    public static PartitionResult partition(List<Entity> entities, int mergeRadius) {
        if (entities.isEmpty()) {
            return new PartitionResult(Collections.emptyList(), Collections.emptyMap());
        }

        Map<Long, List<Entity>> chunkToEntities = new HashMap<>();
        for (Entity e : entities) {
            ChunkPos cp = new ChunkPos(e.blockPosition());
            long key = ChunkPos.asLong(cp.x, cp.z);
            chunkToEntities.computeIfAbsent(key, k -> new ArrayList<>()).add(e);
        }

        List<Long> chunkKeys = new ArrayList<>(chunkToEntities.keySet());
        int numChunks = chunkKeys.size();

        Map<Long, Integer> chunkIndex = new HashMap<>(numChunks * 2);
        for (int i = 0; i < numChunks; i++) {
            chunkIndex.put(chunkKeys.get(i), i);
        }

        int[] parent = new int[numChunks];
        int[] rank   = new int[numChunks];
        for (int i = 0; i < numChunks; i++) parent[i] = i;

        for (int i = 0; i < numChunks; i++) {
            long key = chunkKeys.get(i);
            int cx = ChunkPos.getX(key);
            int cz = ChunkPos.getZ(key);

            for (int dx = -mergeRadius; dx <= mergeRadius; dx++) {
                for (int dz = -mergeRadius; dz <= mergeRadius; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    long neighborKey = ChunkPos.asLong(cx + dx, cz + dz);
                    Integer neighborIdx = chunkIndex.get(neighborKey);
                    if (neighborIdx != null) {
                        union(parent, rank, i, neighborIdx);
                    }
                }
            }
        }

        Map<Integer, Integer> rootToRegionIndex = new HashMap<>();
        List<List<Entity>> regions = new ArrayList<>();

        for (int i = 0; i < numChunks; i++) {
            long key = chunkKeys.get(i);
            int root = find(parent, i);

            int regionIdx = rootToRegionIndex.computeIfAbsent(root, r -> {
                int idx = regions.size();
                regions.add(new ArrayList<>());
                return idx;
            });

            regions.get(regionIdx).addAll(chunkToEntities.get(key));
        }

        return new PartitionResult(regions, Collections.emptyMap());
    }

    private static int find(int[] parent, int i) {
        if (parent[i] != i) parent[i] = find(parent, parent[i]);
        return parent[i];
    }

    private static void union(int[] parent, int[] rank, int a, int b) {
        int rA = find(parent, a), rB = find(parent, b);
        if (rA == rB) return;
        if      (rank[rA] < rank[rB]) parent[rA] = rB;
        else if (rank[rA] > rank[rB]) parent[rB] = rA;
        else                          { parent[rB] = rA; rank[rA]++; }
    }
}

