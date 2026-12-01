/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.neoforged.neoforge.tessera.tick.RegionTickProfiler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The profiler's own arithmetic.
 *
 * <h2>Why a profiler needs tests at all</h2>
 * Because it is about to be used to decide what gets optimised, and a measurement instrument that is
 * quietly wrong is worse than none: it does not fail, it just points at the wrong thing and takes
 * the next few days with it. Two parts of this can be wrong without anything looking wrong — the
 * merge across threads, since region phases are recorded on workers and read on the server thread,
 * and the percentiles, since a log histogram invites reporting a precision it does not have.
 *
 * <h2>What is deliberately not asserted</h2>
 * Exact durations. The clock is real and the samples are approximate, so every timing assertion here
 * is a band rather than a value. Pinning a nanosecond count would make this test fail on a busy
 * build machine and teach everyone to ignore it.
 */
public class RegionTickProfilerTest {
    /** Long enough that scheduler jitter cannot move it into another power-of-two bucket. */
    private static final long SAMPLE_NANOS = 8_000_000L;

    /** Records one sample of roughly {@code nanos} by backdating the start stamp. */
    private static void record(RegionTickProfiler.Phase phase, long nanos) {
        RegionTickProfiler.end(phase, System.nanoTime() - nanos);
    }

    private static RegionTickProfiler.PhaseReport rowFor(RegionTickProfiler.Phase phase) {
        List<RegionTickProfiler.PhaseReport> rows = RegionTickProfiler.report();
        return rows.stream()
                .filter(row -> row.phase().equals(phase.label()))
                .findFirst()
                .orElseThrow();
    }

    @BeforeEach
    void clear() {
        RegionTickProfiler.reset();
    }

    @Test
    @DisplayName("a phase nobody recorded reports zero rather than being absent")
    void unusedPhasesStillAppear() {
        // The panel has to be able to say "this never ran", which is the whole point of pairing a
        // counter with the thing that proves it was reached. A missing row reads as an oversight.
        RegionTickProfiler.PhaseReport row = rowFor(RegionTickProfiler.Phase.CHUNK_WORK);

        assertThat(row.count()).isZero();
        assertThat(row.totalNanos()).isZero();
        assertThat(row.maxNanos()).isZero();
        assertThat(row.meanMicros()).isZero();
    }

    @Test
    @DisplayName("samples land in the phase they were recorded against, and nowhere else")
    void phasesAreKeptApart() {
        record(RegionTickProfiler.Phase.ENTITIES, SAMPLE_NANOS);
        record(RegionTickProfiler.Phase.ENTITIES, SAMPLE_NANOS);
        record(RegionTickProfiler.Phase.INBOX_DRAIN, SAMPLE_NANOS);

        assertThat(rowFor(RegionTickProfiler.Phase.ENTITIES).count()).isEqualTo(2);
        assertThat(rowFor(RegionTickProfiler.Phase.INBOX_DRAIN).count()).isEqualTo(1);
        assertThat(rowFor(RegionTickProfiler.Phase.BLOCK_ENTITIES).count()).isZero();
    }

    @Test
    @DisplayName("samples recorded on region workers are merged into the report")
    void samplesFromEveryThreadAreMerged() throws Exception {
        int threads = 4;
        int perThread = 5;
        CountDownLatch done = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            Thread worker = new Thread(() -> {
                for (int sample = 0; sample < perThread; sample++) {
                    record(RegionTickProfiler.Phase.ENTITIES, SAMPLE_NANOS);
                }
                done.countDown();
            }, "tessera-region-test-" + i);
            worker.start();
        }

        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();

        // Accumulation is thread-local so the hot path costs nothing; that only works if the report
        // walks every thread's array. Reading the caller's own accumulator would report zero here —
        // this test is what stands between "the workers are idle" and "the workers are invisible".
        RegionTickProfiler.PhaseReport row = rowFor(RegionTickProfiler.Phase.ENTITIES);
        assertThat(row.count()).isEqualTo((long) threads * perThread);
        assertThat(row.totalNanos()).isGreaterThanOrEqualTo(SAMPLE_NANOS * threads * perThread);
    }

    @Test
    @DisplayName("the percentile is an upper bound that actually contains the samples")
    void percentilesBoundTheSamples() {
        for (int i = 0; i < 20; i++) {
            record(RegionTickProfiler.Phase.BARRIER, SAMPLE_NANOS);
        }

        RegionTickProfiler.PhaseReport row = rowFor(RegionTickProfiler.Phase.BARRIER);
        long sampleMicros = SAMPLE_NANOS / 1_000L;

        // Every sample is the same size, so both percentiles must land in the band containing it.
        // Reported as an upper bound: the histogram knows the sample is inside a power-of-two band
        // and interpolating within it would invent the rest of the digits.
        assertThat(row.medianUpperBoundMicros())
                .as("the median band must contain a %d us sample", sampleMicros)
                .isGreaterThanOrEqualTo(sampleMicros)
                .isLessThan(sampleMicros * 4);
        assertThat(row.p95UpperBoundMicros()).isGreaterThanOrEqualTo(row.medianUpperBoundMicros());
        assertThat(row.maxNanos()).isGreaterThanOrEqualTo(SAMPLE_NANOS);
    }

    @Test
    @DisplayName("parallelism is entity CPU time over barrier wall time, not a ratio of like to like")
    void parallelismComparesCpuTimeToWallTime() {
        // Four regions, each spending one sample's worth of CPU, while the server thread waited once.
        for (int i = 0; i < 4; i++) {
            record(RegionTickProfiler.Phase.ENTITIES, SAMPLE_NANOS);
        }
        record(RegionTickProfiler.Phase.BARRIER, SAMPLE_NANOS);

        // Near four, not near one: the number says how many workers were busy while the server
        // thread waited. A profiler that summed the two phases into one total would report neither.
        assertThat(RegionTickProfiler.parallelism()).isBetween(3.0, 5.0);
    }

    @Test
    @DisplayName("with no barrier at all the ratio is zero rather than a division by zero")
    void parallelismWithoutABarrierIsZero() {
        record(RegionTickProfiler.Phase.ENTITIES, SAMPLE_NANOS);

        assertThat(RegionTickProfiler.parallelism()).isZero();
    }
}
