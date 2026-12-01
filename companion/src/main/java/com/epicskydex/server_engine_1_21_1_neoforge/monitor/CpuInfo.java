package com.epicskydex.server_engine_1_21_1_neoforge.monitor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What CPU this server is actually running on.
 * <p>
 * Read once and cached: the sources are a file read and an environment variable, neither of which
 * changes while the JVM is up, and the live monitor asks for them on every invocation.
 * <p>
 * Where a value cannot be determined it says so rather than guessing. Physical core count in
 * particular has no portable API — on Linux it is derivable from {@code /proc/cpuinfo}, on Windows
 * it needs WMI or JNI, and a fabricated number here would be read as a measurement by whoever is
 * sizing the worker pool from this panel.
 */
public final class CpuInfo {
    private static final String MODEL = detectModel();
    private static final int LOGICAL = Runtime.getRuntime().availableProcessors();
    private static final int PHYSICAL = detectPhysicalCores();

    private CpuInfo() {}

    /** {@return the CPU model string, or a description of the architecture if it is unavailable} */
    public static String model() {
        return MODEL;
    }

    /** {@return logical processors as the JVM sees them — the number the worker pool is sized from} */
    public static int logicalCores() {
        return LOGICAL;
    }

    /** {@return physical cores, or -1 where the platform does not expose them} */
    public static int physicalCores() {
        return PHYSICAL;
    }

    /** {@return a one-line topology summary for the panel header} */
    public static String topologyString() {
        StringBuilder sb = new StringBuilder();
        if (PHYSICAL > 0) {
            sb.append(PHYSICAL).append(" core");
            if (PHYSICAL != 1) {
                sb.append('s');
            }
            sb.append(" / ");
        }
        sb.append(LOGICAL).append(" thread");
        if (LOGICAL != 1) {
            sb.append('s');
        }
        sb.append(' ').append(System.getProperty("os.arch", "?"));
        return sb.toString();
    }

    private static String detectModel() {
        // Linux and most containers: the authoritative name.
        String fromProc = firstProcCpuinfoValue("model name");
        if (fromProc != null) {
            return fromProc;
        }

        // Windows: not the marketing name, but it identifies the part and needs no native call.
        String identifier = System.getenv("PROCESSOR_IDENTIFIER");
        if (identifier != null && !identifier.isBlank()) {
            return identifier.trim();
        }

        return System.getProperty("os.arch", "unknown") + " (model not exposed by this platform)";
    }

    /**
     * Counts distinct {@code physical id} + {@code core id} pairs in {@code /proc/cpuinfo}, which is
     * the only portable-enough way to tell cores from hardware threads without native code.
     *
     * @return the count, or -1 where {@code /proc/cpuinfo} is unavailable or does not carry the fields
     */
    private static int detectPhysicalCores() {
        List<String> lines = readProcCpuinfo();
        if (lines == null) {
            return -1;
        }

        Set<String> cores = new HashSet<>();
        String packageId = "0";
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (key.equals("physical id")) {
                packageId = value;
            } else if (key.equals("core id")) {
                cores.add(packageId + ':' + value);
            }
        }
        return cores.isEmpty() ? -1 : cores.size();
    }

    private static String firstProcCpuinfoValue(String key) {
        List<String> lines = readProcCpuinfo();
        if (lines == null) {
            return null;
        }
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equals(key)) {
                String value = line.substring(colon + 1).trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return null;
    }

    private static List<String> readProcCpuinfo() {
        Path path = Path.of("/proc/cpuinfo");
        if (!Files.isReadable(path)) {
            return null;
        }
        try {
            return Files.readAllLines(path, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
