package com.epicskydex.asyncengine.mixin;

import com.epicskydex.asyncengine.config.AsyncEngineConfig;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * One RW lock per PoiManager instance (= per dimension) instead of Guava Striped:
 * POI writes are rare (block placed/broken, ticket take/release), reads are short, and
 * readers never block readers - so striping buys nothing here while range queries would
 * need multi-stripe acquisition with lock-ordering headaches. If telemetry ever shows
 * write contention on the read path, Striped<ReadWriteLock> keyed by SectionPos.asLong()
 * inside getInChunk is the escalation path.
 *
 * find/findAll/findClosest/getRandom/getCountInRange all funnel through getInRange or
 * getInSquare internally, so wrapping those two covers the whole query surface
 * (reentrant read lock makes the nesting harmless).
 */
@Mixin(PoiManager.class)
public abstract class MixinPoiManager {

    @Unique
    private final ReentrantReadWriteLock asyncengine$poiLock = new ReentrantReadWriteLock();

    @Unique
    private boolean asyncengine$off() {
        return !AsyncEngineConfig.POI_THREAD_GUARD.get();
    }

    // ---- reads ----------------------------------------------------------------
    // Streams MUST be materialized inside the lock. Handing the lazy stream back and
    // letting the caller consume it after unlock would reintroduce the exact race
    // (zombie MoveThroughVillageGoal on a worker vs. distance tracker on main).

    @WrapMethod(method = "getInSquare")
    private Stream<PoiRecord> asyncengine$lockGetInSquare(
            Predicate<Holder<PoiType>> typePredicate, BlockPos pos, int distance,
            PoiManager.Occupancy occupancy, Operation<Stream<PoiRecord>> original) {
        if (asyncengine$off()) return original.call(typePredicate, pos, distance, occupancy);
        asyncengine$poiLock.readLock().lock();
        try {
            List<PoiRecord> snapshot = original.call(typePredicate, pos, distance, occupancy).toList();
            return snapshot.stream();
        } finally {
            asyncengine$poiLock.readLock().unlock();
        }
    }

    @WrapMethod(method = "getInRange")
    private Stream<PoiRecord> asyncengine$lockGetInRange(
            Predicate<Holder<PoiType>> typePredicate, BlockPos pos, int distance,
            PoiManager.Occupancy occupancy, Operation<Stream<PoiRecord>> original) {
        if (asyncengine$off()) return original.call(typePredicate, pos, distance, occupancy);
        asyncengine$poiLock.readLock().lock();
        try {
            List<PoiRecord> snapshot = original.call(typePredicate, pos, distance, occupancy).toList();
            return snapshot.stream();
        } finally {
            asyncengine$poiLock.readLock().unlock();
        }
    }

    @WrapMethod(method = "exists")
    private boolean asyncengine$lockExists(
            BlockPos pos, Predicate<Holder<PoiType>> predicate, Operation<Boolean> original) {
        if (asyncengine$off()) return original.call(pos, predicate);
        asyncengine$poiLock.readLock().lock();
        try {
            return original.call(pos, predicate);
        } finally {
            asyncengine$poiLock.readLock().unlock();
        }
    }

    @WrapMethod(method = "getType")
    private Optional<Holder<PoiType>> asyncengine$lockGetType(
            BlockPos pos, Operation<Optional<Holder<PoiType>>> original) {
        if (asyncengine$off()) return original.call(pos);
        asyncengine$poiLock.readLock().lock();
        try {
            return original.call(pos);
        } finally {
            asyncengine$poiLock.readLock().unlock();
        }
    }

    // ---- writes ---------------------------------------------------------------

    @WrapMethod(method = "take")
    private Optional<BlockPos> asyncengine$lockTake(
            Predicate<Holder<PoiType>> typePredicate,
            BiPredicate<Holder<PoiType>, BlockPos> combinedPredicate,
            BlockPos pos, int distance, Operation<Optional<BlockPos>> original) {
        if (asyncengine$off()) return original.call(typePredicate, combinedPredicate, pos, distance);
        asyncengine$poiLock.writeLock().lock();
        try {
            // take() internally runs a getInRange query -> nested read lock while we hold
            // write. ReentrantReadWriteLock explicitly allows that (lock downgrade rules).
            return original.call(typePredicate, combinedPredicate, pos, distance);
        } finally {
            asyncengine$poiLock.writeLock().unlock();
        }
    }

    @WrapMethod(method = "release")
    private boolean asyncengine$lockRelease(BlockPos pos, Operation<Boolean> original) {
        if (asyncengine$off()) return original.call(pos);
        asyncengine$poiLock.writeLock().lock();
        try {
            return original.call(pos);
        } finally {
            asyncengine$poiLock.writeLock().unlock();
        }
    }

    @WrapMethod(method = "add")
    private void asyncengine$lockAdd(BlockPos pos, Holder<PoiType> type, Operation<Void> original) {
        if (asyncengine$off()) { original.call(pos, type); return; }
        asyncengine$poiLock.writeLock().lock();
        try {
            original.call(pos, type);
        } finally {
            asyncengine$poiLock.writeLock().unlock();
        }
    }

    @WrapMethod(method = "remove")
    private void asyncengine$lockRemove(BlockPos pos, Operation<Void> original) {
        if (asyncengine$off()) { original.call(pos); return; }
        asyncengine$poiLock.writeLock().lock();
        try {
            original.call(pos);
        } finally {
            asyncengine$poiLock.writeLock().unlock();
        }
    }

    // Looks like a read, isn't one: runAllUpdates() inside the distance tracker mutates
    // the LongLinkedOpenHashSet level-queues. That's the stack from the crash report.
    @WrapMethod(method = "sectionsToVillage")
    private int asyncengine$lockSectionsToVillage(SectionPos sectionPos, Operation<Integer> original) {
        if (asyncengine$off()) return original.call(sectionPos);
        asyncengine$poiLock.writeLock().lock();
        try {
            return original.call(sectionPos);
        } finally {
            asyncengine$poiLock.writeLock().unlock();
        }
    }

    @WrapMethod(method = "tick")
    private void asyncengine$lockTick(BooleanSupplier aheadOfTime, Operation<Void> original) {
        if (asyncengine$off()) { original.call(aheadOfTime); return; }
        asyncengine$poiLock.writeLock().lock();
        try {
            original.call(aheadOfTime);
        } finally {
            asyncengine$poiLock.writeLock().unlock();
        }
    }

    // Called from chunk load paths, which under C2ME means foreign worker threads.
    // The lock doesn't care who calls, that's the point.
    @WrapMethod(method = "checkConsistencyWithBlocks")
    private void asyncengine$lockConsistency(
            SectionPos sectionPos, LevelChunkSection section, Operation<Void> original) {
        if (asyncengine$off()) { original.call(sectionPos, section); return; }
        asyncengine$poiLock.writeLock().lock();
        try {
            original.call(sectionPos, section);
        } finally {
            asyncengine$poiLock.writeLock().unlock();
        }
    }

    // known limit: getOrLoad inside a query can theoretically pull section data from
    // disk while we hold the read lock. Never seen it in the logs so far since goals
    // only query around loaded chunks - keep an eye on it if tick freezes show up here.
}
