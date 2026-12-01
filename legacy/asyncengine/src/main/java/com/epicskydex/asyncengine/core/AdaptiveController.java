package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class AdaptiveController {

    public enum State {
        HEALTHY,
        STRESSED,
        DEGRADED,
        EMERGENCY_SYNC
    }

    private static final AtomicReference<State> CURRENT_STATE = new AtomicReference<>(State.HEALTHY);

    private static final AtomicInteger BAD_TICK_COUNTER = new AtomicInteger(0);

    private static final AtomicInteger GOOD_TICK_COUNTER = new AtomicInteger(0);

    private static volatile long emergencyStartTick = -1;

    private static final int STRESSED_THRESHOLD      = 10;
    private static final int STRESSED_RECOVERY       = 50;
    private static final int DEGRADED_THRESHOLD      = 30;
    private static final int DEGRADED_RECOVERY       = 100;
    private static final int EMERGENCY_THRESHOLD     = 20;
    private static final int EMERGENCY_RECOVERY      = 200;

    private static final AtomicInteger EFFECTIVE_FLUSH_BUDGET_MS = new AtomicInteger(-1);

    private static final AtomicInteger EFFECTIVE_WORKER_THREADS = new AtomicInteger(-1);

    private static volatile boolean asyncEntityTickingEnabled = true;

    public static volatile boolean FORCE_SYNC_MODE = false;

    public static void evaluate(boolean hasActiveAnomaly, long currentTick,
                                 int configBudgetMs, int configWorkers) {
        if (FORCE_SYNC_MODE) {
            if (CURRENT_STATE.get() != State.EMERGENCY_SYNC) {
                transitionTo(State.EMERGENCY_SYNC, currentTick, "Admin-Override (FORCE_SYNC_MODE)");
            }
            return;
        }

        State state = CURRENT_STATE.get();

        if (hasActiveAnomaly) {
            GOOD_TICK_COUNTER.set(0);
            int badTicks = BAD_TICK_COUNTER.incrementAndGet();

            switch (state) {
                case HEALTHY -> {
                    if (badTicks >= STRESSED_THRESHOLD) {
                        transitionTo(State.STRESSED, currentTick, badTicks + " consecutive bad ticks");
                    }
                }
                case STRESSED -> {
                    if (badTicks >= DEGRADED_THRESHOLD) {
                        transitionTo(State.DEGRADED, currentTick, "Stress haelt nach " + badTicks + " Ticks an");
                    }
                }
                case DEGRADED -> {
                    if (badTicks >= EMERGENCY_THRESHOLD) {
                        transitionTo(State.EMERGENCY_SYNC, currentTick, "Kritischer Zustand nach " + badTicks + " Ticks");
                    }
                }
                case EMERGENCY_SYNC -> {

                }
            }
        } else {
            BAD_TICK_COUNTER.set(0);
            int goodTicks = GOOD_TICK_COUNTER.incrementAndGet();

            switch (state) {
                case STRESSED -> {
                    if (goodTicks >= STRESSED_RECOVERY) {
                        transitionTo(State.HEALTHY, currentTick, goodTicks + " consecutive good ticks");
                    }
                }
                case DEGRADED -> {
                    if (goodTicks >= DEGRADED_RECOVERY) {
                        transitionTo(State.STRESSED, currentTick, "recovery after " + goodTicks + " ticks");
                    }
                }
                case EMERGENCY_SYNC -> {

                    long ticksInEmergency = currentTick - emergencyStartTick;
                    if (ticksInEmergency >= EMERGENCY_RECOVERY && goodTicks >= 20) {
                        transitionTo(State.DEGRADED, currentTick,
                            "Auto-Recovery nach " + ticksInEmergency + " Ticks im Emergency-Modus");
                    }
                }
                default -> {  }
            }
        }

        applyStateParameters(CURRENT_STATE.get(), configBudgetMs, configWorkers);
    }

    private static void transitionTo(State newState, long tick, String reason) {
        State oldState = CURRENT_STATE.getAndSet(newState);
        if (oldState == newState) return;

        BAD_TICK_COUNTER.set(0);
        GOOD_TICK_COUNTER.set(0);

        if (newState == State.EMERGENCY_SYNC) {
            emergencyStartTick = tick;
        }

        String direction = isEscalation(oldState, newState) ? "⬆ ESKALATION" : "⬇ ERHOLUNG";
        String logLevel = isEscalation(oldState, newState) ? "ERROR" : "INFO";

        String message = String.format(
            "[AsyncEngine|CircuitBreaker] %s: %s -> %s | Reason: %s | Tick: %d\n" +
            "  Effektiv: Flush-Budget=%dms, Worker-Threads=%s, Async-Entities=%s",
            direction, oldState, newState, reason, tick,
            getEffectiveFlushBudgetMs(),
            EFFECTIVE_WORKER_THREADS.get() == -1 ? "config" : EFFECTIVE_WORKER_THREADS.get(),
            asyncEntityTickingEnabled ? "ON" : "OFF <- FALLBACK ACTIVE"
        );

        if (isEscalation(oldState, newState)) {
            Asyncengine.LOGGER.error(message);
        } else {
            Asyncengine.LOGGER.info(message);
        }

        if (newState == State.EMERGENCY_SYNC) {
            Asyncengine.LOGGER.error(
                "[AsyncEngine|CircuitBreaker] ══ EMERGENCY SYNC AKTIV ══\n" +
                "  Async-Entity-Ticking wurde DEAKTIVIERT.\n" +
                "  Server running in full sync mode (slower, but correct).\n" +
                "  Auto-Recovery versucht nach {} Ticks wenn Bedingungen sich verbessern.\n" +
                "  Manueller Reset: FORCE_SYNC_MODE=false in der Config.",
                EMERGENCY_RECOVERY
            );
        }
    }

    private static void applyStateParameters(State state, int configBudgetMs, int configWorkers) {
        switch (state) {
            case HEALTHY -> {
                EFFECTIVE_FLUSH_BUDGET_MS.set(-1);
                EFFECTIVE_WORKER_THREADS.set(-1);
                asyncEntityTickingEnabled = true;
            }
            case STRESSED -> {

                int stressedBudget = Math.min((int)(configBudgetMs * 1.5), 20);
                EFFECTIVE_FLUSH_BUDGET_MS.set(stressedBudget);
                EFFECTIVE_WORKER_THREADS.set(-1);
                asyncEntityTickingEnabled = true;
            }
            case DEGRADED -> {

                int degradedBudget = Math.min((int)(configBudgetMs * 2.5), 30);
                int reducedWorkers = Math.max(1, configWorkers / 2);
                EFFECTIVE_FLUSH_BUDGET_MS.set(degradedBudget);
                EFFECTIVE_WORKER_THREADS.set(reducedWorkers);
                asyncEntityTickingEnabled = true;
            }
            case EMERGENCY_SYNC -> {

                EFFECTIVE_FLUSH_BUDGET_MS.set(40);
                EFFECTIVE_WORKER_THREADS.set(1);
                asyncEntityTickingEnabled = false;
            }
        }
    }

    public static int getEffectiveFlushBudgetMs() {
        int override = EFFECTIVE_FLUSH_BUDGET_MS.get();
        return override >= 0 ? override : -1;
    }

    public static int getEffectiveWorkerThreads() {
        return EFFECTIVE_WORKER_THREADS.get();
    }

    public static boolean isAsyncEntityTickingEnabled() {
        return asyncEntityTickingEnabled && !FORCE_SYNC_MODE;
    }

    public static State getCurrentState() { return CURRENT_STATE.get(); }

    public static String getStatusString() {
        State s = CURRENT_STATE.get();
        return switch (s) {
            case HEALTHY       -> "✅ HEALTHY";
            case STRESSED      -> "🟡 STRESSED (Budget +" + getEffectiveFlushBudgetMs() + "ms)";
            case DEGRADED      -> "🔴 DEGRADED (Worker halbiert, Budget max)";
            case EMERGENCY_SYNC-> "🚨 EMERGENCY_SYNC (Async DEAKTIVIERT)";
        };
    }

    private static boolean isEscalation(State from, State to) {
        int[] order = {0, 1, 2, 3};
        return stateOrder(to) > stateOrder(from);
    }

    private static int stateOrder(State s) {
        return switch (s) {
            case HEALTHY -> 0; case STRESSED -> 1;
            case DEGRADED -> 2; case EMERGENCY_SYNC -> 3;
        };
    }

    public static void reset() {
        CURRENT_STATE.set(State.HEALTHY);
        BAD_TICK_COUNTER.set(0);
        GOOD_TICK_COUNTER.set(0);
        EFFECTIVE_FLUSH_BUDGET_MS.set(-1);
        EFFECTIVE_WORKER_THREADS.set(-1);
        asyncEntityTickingEnabled = true;
        emergencyStartTick = -1;
    }
}

