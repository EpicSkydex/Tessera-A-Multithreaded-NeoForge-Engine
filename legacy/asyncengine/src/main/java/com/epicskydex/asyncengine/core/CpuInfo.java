package com.epicskydex.asyncengine.core;

import com.epicskydex.asyncengine.Asyncengine;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class CpuInfo {

    private static String model = "Unknown CPU";
    private static int physicalCores = -1;
    private static int sockets = -1;
    private static boolean detected = false;

    public static void detect() {
        if (detected) return;
        detected = true;
        String os = System.getProperty("os.name", "").toLowerCase();
        try {
            if (os.contains("linux")) detectLinux();
            else if (os.contains("win")) detectWindows();
            else if (os.contains("mac") || os.contains("darwin")) detectMac();
            else detectFallback();
        } catch (Throwable t) {
            detectFallback();
        }
        if (model == null || model.isBlank()) model = "Unknown CPU";
        Asyncengine.LOGGER.info("[AsyncEngine|CPU] {} ({})", model, topologyString());
    }

    private static void detectLinux() throws Exception {
        Path p = Path.of("/proc/cpuinfo");
        if (!Files.exists(p)) {
            detectFallback();
            return;
        }
        List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
        Set<String> physicalIds = new HashSet<>();
        int coresPerSocket = -1;
        for (String line : lines) {
            String lower = line.toLowerCase();
            if (model.equals("Unknown CPU") && lower.startsWith("model name")) {
                model = afterColon(line);
            } else if (lower.startsWith("physical id")) {
                physicalIds.add(afterColon(line));
            } else if (coresPerSocket < 0 && lower.startsWith("cpu cores")) {
                coresPerSocket = parseIntSafe(afterColon(line));
            }
        }
        sockets = physicalIds.isEmpty() ? 1 : physicalIds.size();
        if (coresPerSocket > 0) physicalCores = coresPerSocket * sockets;
    }

    private static void detectWindows() {
        String fromRegistry = runCommand(new String[]{
            "reg", "query",
            "HKLM\\HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0",
            "/v", "ProcessorNameString"
        });
        if (fromRegistry != null) {
            for (String line : fromRegistry.split("\\r?\\n")) {
                int idx = line.indexOf("REG_SZ");
                if (idx >= 0) {
                    model = line.substring(idx + 6).trim();
                    break;
                }
            }
        }
        if (model.equals("Unknown CPU")) {
            String env = System.getenv("PROCESSOR_IDENTIFIER");
            if (env != null && !env.isBlank()) model = env.trim();
        }
        detectFallback();
    }

    private static void detectMac() {
        String brand = runCommand(new String[]{"sysctl", "-n", "machdep.cpu.brand_string"});
        if (brand != null && !brand.isBlank()) model = brand.trim();
        String cores = runCommand(new String[]{"sysctl", "-n", "hw.physicalcpu"});
        if (cores != null) physicalCores = parseIntSafe(cores.trim());
        sockets = 1;
    }

    private static void detectFallback() {
        if (sockets < 0) sockets = 1;
    }

    private static String runCommand(String[] cmd) {
        try {
            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append('\n');
            }
            proc.waitFor();
            return out.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String afterColon(String line) {
        int idx = line.indexOf(':');
        return idx >= 0 ? line.substring(idx + 1).trim() : line.trim();
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return -1;
        }
    }

    public static String model() {
        return model;
    }

    public static int logicalProcessors() {
        return Runtime.getRuntime().availableProcessors();
    }

    public static int physicalCores() {
        return physicalCores;
    }

    public static int sockets() {
        return sockets;
    }

    public static String topologyString() {
        int logical = logicalProcessors();
        StringBuilder sb = new StringBuilder();
        if (physicalCores > 0) sb.append(physicalCores).append(" cores / ");
        sb.append(logical).append(" threads");
        if (sockets > 1) sb.append(", ").append(sockets).append(" sockets");
        return sb.toString();
    }

    private CpuInfo() {}
}

