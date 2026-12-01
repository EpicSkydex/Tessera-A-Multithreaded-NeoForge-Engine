/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.tessera;

import java.io.PrintStream;

/**
 * Tessera's console presentation: the boot banner, the ready block, and the colours.
 *
 * <h2>Why this writes to {@link System#out} instead of the logger</h2>
 * Colour codes written through log4j end up in {@code latest.log} as well as on the terminal, and a
 * log file full of escape sequences is worse to read than an uncoloured one — every {@code grep},
 * every pasted stack trace, every bug report carries the noise. The banner and the ready block are
 * presentation, not records, so they go straight to the terminal and leave the log alone.
 * <p>
 * Everything that is actually a <i>record</i> — counters, violations, partitions — still goes
 * through the logger uncoloured, because that is what someone will read afterwards.
 *
 * <h2>When colour is used</h2>
 * Only when the process looks like it is attached to a terminal ({@link System#console()} is
 * non-null) and {@code -Dneoforge.tessera.ansi=false} has not been set. Piping the server's output
 * to a file, or running it under a panel that captures stdout, therefore produces plain text rather
 * than escape sequences — which is the case that makes naive ANSI output annoying.
 */
public final class TesseraConsole {
    /** Set to {@code false} to force plain output even on a terminal. */
    public static final String ANSI_PROPERTY = "neoforge.tessera.ansi";

    private static final boolean COLOUR = detectColour();

    private static final String RESET = "\u001B[0m";
    private static final String GREEN = "\u001B[32m";
    private static final String BRIGHT_GREEN = "\u001B[92m";
    private static final String YELLOW = "\u001B[33m";
    private static final String RED = "\u001B[31m";
    private static final String CYAN = "\u001B[36m";
    private static final String DIM = "\u001B[2m";
    /** White on red, for the failures that end the server. */
    private static final String CRITICAL = "\u001B[1;37;41m";

    private TesseraConsole() {}

    private static boolean detectColour() {
        if ("false".equalsIgnoreCase(System.getProperty(ANSI_PROPERTY))) {
            return false;
        }
        // No console means stdout is redirected — a file, a pipe, a management panel. Escape codes
        // there are litter rather than colour.
        return System.console() != null;
    }

    /** {@return whether colour is being emitted} */
    public static boolean colour() {
        return COLOUR;
    }

    private static String wrap(String code, String text) {
        return COLOUR ? code + text + RESET : text;
    }

    /** Ordinary engine output. */
    public static String info(String text) {
        return wrap(GREEN, text);
    }

    /** Something an operator should look at but that does not stop anything. */
    public static String warn(String text) {
        return wrap(YELLOW, text);
    }

    /** Something went wrong. */
    public static String error(String text) {
        return wrap(RED, text);
    }

    /** Something went wrong badly enough that the server is not going to continue. */
    public static String critical(String text) {
        return wrap(CRITICAL, text);
    }

    /** Secondary detail — versions, counts, the small print under a heading. */
    public static String dim(String text) {
        return wrap(DIM, text);
    }

    /**
     * Prints the boot banner. Called once, as the engine initialises.
     * <p>
     * Deliberately printed before anything else the engine says, so that an operator scrolling back
     * through a long boot can find where Tessera started in one glance.
     */
    public static void printBanner(String version, int workers, String ownershipPolicy, boolean parallel) {
        PrintStream out = System.out;
        out.println();
        out.println(wrap(CYAN, "    ████████╗███████╗███████╗███████╗███████╗██████╗  █████╗ "));
        out.println(wrap(CYAN, "    ╚══██╔══╝██╔════╝██╔════╝██╔════╝██╔════╝██╔══██╗██╔══██╗"));
        out.println(wrap(CYAN, "       ██║   █████╗  ███████╗███████╗█████╗  ██████╔╝███████║"));
        out.println(wrap(CYAN, "       ██║   ██╔══╝  ╚════██║╚════██║██╔══╝  ██╔══██╗██╔══██║"));
        out.println(wrap(CYAN, "       ██║   ███████╗███████║███████║███████╗██║  ██║██║  ██║"));
        out.println(wrap(CYAN, "       ╚═╝   ╚══════╝╚══════╝╚══════╝╚══════╝╚═╝  ╚═╝╚═╝  ╚═╝"));
        out.println();
        out.println(wrap(BRIGHT_GREEN, "       Regionised multithreading for NeoForge")
                + wrap(DIM, "   ·   by EpicSkydex"));
        out.println(wrap(DIM, "       " + version));
        out.println();
        out.println("       " + wrap(GREEN, "Ownership") + "  " + ownershipPolicy
                + "        " + wrap(GREEN, "Parallel") + "  " + (parallel ? "on, " + workers + " worker(s)" : "off"));
        out.println(wrap(DIM, "       A region owns its ground. One thread may touch it. Nothing else may."));
        out.println();
        out.flush();
    }

    /**
     * Prints the ready block, once the server has finished starting.
     * <p>
     * Separate from vanilla's {@code Done (x.xxxs)} on purpose: that line says the server is
     * listening, this one says what Tessera is actually going to do to the tick, which is the part
     * an operator wants confirmed before letting players in.
     */
    public static void printReady(int regions, int workers, boolean parallel, boolean shadowMode) {
        PrintStream out = System.out;
        String bar = "  ╔" + "═".repeat(62) + "╗";
        String end = "  ╚" + "═".repeat(62) + "╝";
        out.println();
        out.println(wrap(BRIGHT_GREEN, bar));
        out.println(wrap(BRIGHT_GREEN, "  ║") + wrap(BRIGHT_GREEN, pad("   TESSERA READY   ·   Hello World", 62)) + wrap(BRIGHT_GREEN, "║"));
        out.println(wrap(BRIGHT_GREEN, "  ║") + pad("   " + (parallel
                ? workers + " region worker(s) standing by"
                : "sequential — set -Dneoforge.tessera.parallel=true"), 62) + wrap(BRIGHT_GREEN, "║"));
        if (shadowMode) {
            out.println(wrap(BRIGHT_GREEN, "  ║") + wrap(YELLOW, pad("   tracker shadow ON — the server will stop on divergence", 62))
                    + wrap(BRIGHT_GREEN, "║"));
        }
        out.println(wrap(BRIGHT_GREEN, end));
        out.println();
        out.flush();
    }

    private static String pad(String text, int width) {
        if (text.length() >= width) {
            return text.substring(0, width);
        }
        return text + " ".repeat(width - text.length());
    }
}
