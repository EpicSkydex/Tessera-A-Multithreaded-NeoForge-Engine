package com.epicskydex.asyncengine.command;

import com.epicskydex.asyncengine.core.AdaptiveController;
import com.epicskydex.asyncengine.core.AsyncRegionScheduler;
import com.epicskydex.asyncengine.core.BlockEntityProfiler;
import com.epicskydex.asyncengine.core.CpuMonitor;
import com.epicskydex.asyncengine.core.CpuTopology;
import com.epicskydex.asyncengine.core.ModCompatRegistry;
import com.epicskydex.asyncengine.core.SuspendedEntityRegistry;
import com.epicskydex.asyncengine.core.SyncEntityRegistry;
import com.epicskydex.asyncengine.core.TelemetrySystem;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class AsyncEngineCommand {

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
            Commands.literal("asyncengine")
                .requires(src -> src.hasPermission(2))

                .then(Commands.literal("status")
                    .executes(ctx -> {
                        ctx.getSource().sendSuccess(() -> Component.literal(buildStatusPanel()), false);
                        return 1;
                    }))

                .then(Commands.literal("info")
                    .executes(ctx -> {
                        AdaptiveController.State state = AdaptiveController.getCurrentState();
                        boolean deferring = ModCompatRegistry.DEFER_ENTITY_TICKING_TO_ASYNC;
                        ctx.getSource().sendSuccess(() -> Component.literal(
                            "\u00a76[AsyncEngine] Info\u00a7r\n" +
                            "\u00a77Mode:\u00a7r " + (deferring ? "\u00a7eCooperative with Async mod\u00a7r" : "\u00a7aStandalone\u00a7r") + "\n" +
                            "\u00a77Circuit breaker:\u00a7r " + formatState(state) + "\n" +
                            "\u00a77Async mod detected:\u00a7r " + yesNo(ModCompatRegistry.ASYNC_MOD_PRESENT) + "\n" +
                            "\u00a77C2ME detected:\u00a7r " + yesNo(ModCompatRegistry.C2ME_PRESENT) + "\n" +
                            "\u00a77Worker pool active:\u00a7r " + (AsyncRegionScheduler.getPool() != null ? "\u00a7aYes\u00a7r" : "\u00a7cNo\u00a7r") + "\n" +
                            "\u00a77Sync entity types:\u00a7r " + SyncEntityRegistry.count() + "\n" +
                            "\u00a77Suspended entities:\u00a7r " + SuspendedEntityRegistry.count()
                        ), false);
                        return 1;
                    }))

                .then(Commands.literal("stats")
                    .executes(ctx -> {
                        ctx.getSource().sendSuccess(() -> Component.literal(
                            "\u00a76[AsyncEngine] Stats\u00a7r\n" +
                            "\u00a77Usage: \u00a7r/asyncengine stats entity [count]"
                        ), false);
                        return 1;
                    })
                    .then(Commands.literal("entity")
                        .executes(ctx -> sendEntityStats(ctx.getSource(), 10))
                        .then(Commands.argument("count", IntegerArgumentType.integer(1, 50))
                            .executes(ctx -> sendEntityStats(
                                ctx.getSource(),
                                IntegerArgumentType.getInteger(ctx, "count")
                            )))))

                .then(Commands.literal("sync")
                    .then(Commands.literal("list")
                        .executes(ctx -> {
                            StringBuilder sb = new StringBuilder("\u00a76[AsyncEngine] Synchronized entities\u00a7r\n");
                            SyncEntityRegistry.getAll().stream().sorted()
                                .forEach(id -> sb.append("  \u00a77- \u00a7r").append(id).append("\n"));
                            ctx.getSource().sendSuccess(() -> Component.literal(sb.toString()), false);
                            return 1;
                        }))
                    .then(Commands.literal("add")
                        .then(Commands.argument("entityType", StringArgumentType.string())
                            .executes(ctx -> {
                                String id = StringArgumentType.getString(ctx, "entityType");
                                boolean added = SyncEntityRegistry.add(id);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                    added ? "\u00a7a[AsyncEngine] \u00a7r" + id + " added to sync list."
                                          : "\u00a7e[AsyncEngine] \u00a7r" + id + " was already in the list."
                                ), true);
                                return 1;
                            })))
                    .then(Commands.literal("remove")
                        .then(Commands.argument("entityType", StringArgumentType.string())
                            .executes(ctx -> {
                                String id = StringArgumentType.getString(ctx, "entityType");
                                boolean removed = SyncEntityRegistry.remove(id);
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                    removed ? "\u00a7a[AsyncEngine] \u00a7r" + id + " removed from sync list."
                                            : "\u00a7c[AsyncEngine] \u00a7r" + id + " was not in the list."
                                ), true);
                                return 1;
                            }))))

                .then(Commands.literal("toggle")
                    .executes(ctx -> {
                        boolean current = AdaptiveController.FORCE_SYNC_MODE;
                        AdaptiveController.FORCE_SYNC_MODE = !current;
                        String newState = !current ? "\u00a7cDISABLED (sync mode)\u00a7r" : "\u00a7aENABLED\u00a7r";
                        ctx.getSource().sendSuccess(() -> Component.literal(
                            "\u00a76[AsyncEngine] \u00a7rAsync ticking is now " + newState
                        ), true);
                        return 1;
                    }))

                .then(Commands.literal("forceSync")
                    .then(Commands.argument("enabled", StringArgumentType.word())
                        .executes(ctx -> {
                            String val = StringArgumentType.getString(ctx, "enabled");
                            boolean force = val.equalsIgnoreCase("true") || val.equals("1");
                            AdaptiveController.FORCE_SYNC_MODE = force;
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                force ? "\u00a7c[AsyncEngine] Forced synchronous ticking.\u00a7r"
                                      : "\u00a7a[AsyncEngine] Forced sync released. Auto-recovery active.\u00a7r"
                            ), true);
                            return 1;
                        })))

                .then(Commands.literal("profile")
                    .then(Commands.argument("state", StringArgumentType.word())
                        .executes(ctx -> {
                            String val = StringArgumentType.getString(ctx, "state");
                            boolean on = val.equalsIgnoreCase("on") || val.equals("1") || val.equalsIgnoreCase("true");
                            if (on) {
                                BlockEntityProfiler.enable();
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                    "\u00a7a[AsyncEngine] Block-entity profiling ON. Let it run while it lags, then \u00a7f/asyncengine hotspots\u00a7a."
                                ), false);
                            } else {
                                BlockEntityProfiler.disable();
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                    "\u00a7e[AsyncEngine] Block-entity profiling OFF."
                                ), false);
                            }
                            return 1;
                        })))

                .then(Commands.literal("hotspots")
                    .executes(ctx -> {
                        ctx.getSource().sendSuccess(() -> Component.literal(BlockEntityProfiler.report(15)), false);
                        return 1;
                    })
                    .then(Commands.argument("count", IntegerArgumentType.integer(1, 50))
                        .executes(ctx -> {
                            int n = IntegerArgumentType.getInteger(ctx, "count");
                            ctx.getSource().sendSuccess(() -> Component.literal(BlockEntityProfiler.report(n)), false);
                            return 1;
                        })))
        );
    }

    private static String buildStatusPanel() {
        AdaptiveController.State state = AdaptiveController.getCurrentState();
        return CpuMonitor.statusPanel(
            CpuTopology.logicalCores(),
            CpuTopology.get(),
            "\u25cf " + state.name(),
            stateColor(state),
            TelemetrySystem.getRegionCount(),
            TelemetrySystem.getEntitiesTicked(),
            SuspendedEntityRegistry.count(),
            SyncEntityRegistry.count(),
            AdaptiveController.FORCE_SYNC_MODE
        );
    }

    private static int sendEntityStats(CommandSourceStack src, int count) {
        Map<String, Integer> entityCounts = new ConcurrentHashMap<>();
        if (src.getServer() != null) {
            for (ServerLevel level : src.getServer().getAllLevels()) {
                level.getAllEntities().forEach(entity ->
                    entityCounts.merge(entity.getType().toShortString(), 1, Integer::sum));
            }
        }
        StringBuilder sb = new StringBuilder("\u00a76[AsyncEngine] Top-" + count + " entity types\u00a7r\n");
        entityCounts.entrySet().stream()
            .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
            .limit(count)
            .forEach(e -> {
                boolean sync = SyncEntityRegistry.isSynchronized(e.getKey());
                String marker = sync ? " \u00a7c[SYNC]\u00a7r" : "";
                sb.append(String.format("  \u00a77%-40s \u00a7r%d%s\n", e.getKey(), e.getValue(), marker));
            });
        int total = entityCounts.values().stream().mapToInt(Integer::intValue).sum();
        sb.append("\u00a77Total: \u00a7r").append(total).append(" entities");
        src.sendSuccess(() -> Component.literal(sb.toString()), false);
        return 1;
    }

    private static String stateColor(AdaptiveController.State state) {
        return switch (state) {
            case HEALTHY        -> "\u00a7a";
            case STRESSED       -> "\u00a7e";
            case DEGRADED       -> "\u00a7c";
            case EMERGENCY_SYNC -> "\u00a74";
        };
    }

    private static String formatState(AdaptiveController.State state) {
        return stateColor(state) + "\u25cf " + state.name() + "\u00a7r";
    }

    private static String yesNo(boolean b) {
        return b ? "\u00a7aYes\u00a7r" : "\u00a77No\u00a7r";
    }
}

