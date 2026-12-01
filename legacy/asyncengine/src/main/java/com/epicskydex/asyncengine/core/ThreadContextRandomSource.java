package com.epicskydex.asyncengine.core;

import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.util.RandomSource;

public final class ThreadContextRandomSource implements RandomSource {

    private final RandomSource mainThreadSource;

    public ThreadContextRandomSource(RandomSource original) {
        this.mainThreadSource = original;
    }

    private RandomSource src() {
        return ThreadContext.isAsyncWorker()
            ? ThreadContext.getWorkerRandom()
            : mainThreadSource;
    }

    @Override public RandomSource fork()                        { return src().fork(); }
    @Override public PositionalRandomFactory forkPositional()   { return src().forkPositional(); }
    @Override public void setSeed(long seed)                    { src().setSeed(seed); }
    @Override public int nextInt()                              { return src().nextInt(); }
    @Override public int nextInt(int bound)                     { return src().nextInt(bound); }
    @Override public int nextInt(int origin, int bound)         { return src().nextInt(origin, bound); }
    @Override public long nextLong()                            { return src().nextLong(); }
    @Override public boolean nextBoolean()                      { return src().nextBoolean(); }
    @Override public float nextFloat()                          { return src().nextFloat(); }
    @Override public double nextDouble()                        { return src().nextDouble(); }
    @Override public double nextGaussian()                      { return src().nextGaussian(); }
}

