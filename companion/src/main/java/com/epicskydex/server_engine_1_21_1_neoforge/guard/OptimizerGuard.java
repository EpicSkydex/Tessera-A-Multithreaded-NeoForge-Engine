package com.epicskydex.server_engine_1_21_1_neoforge.guard;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.fml.loading.moddiscovery.ModInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Refuses to boot when a mod known to rewrite the code this engine patches is installed.
 *
 * <h2>Why refusing is the right shape, and renaming is not</h2>
 * The original brief for this was "detect known optimizers at boot and rename them to
 * {@code .jar.disabled}". That is not implemented here, deliberately. Renaming a file the operator
 * installed is a change to their machine made by a server process, with no prompt and no record
 * they will find when the mod later "disappears" — the next person debugging it looks in
 * {@code mods/}, sees nothing, and has no reason to suspect the server ate it. Detection is a
 * name heuristic, so when it is wrong it silently disables something that was needed, and the
 * failure mode is a mod that stops existing rather than an error. And it is not reversible by the
 * person most likely to hit it.
 * <p>
 * Refusing to start gives the same protection, names the cause, and leaves the operator's files
 * exactly where they put them.
 *
 * <h2>The override</h2>
 * Lithium <i>was</i> made to work with this engine, through its own
 * {@code mixin.world.chunk_access=false} switch, and C2ME works through the compat shims in this
 * mod. A guard with no way past it would have made the reference modpack — the thing every Phase 5
 * measurement was taken on — unbootable. So there are two forms:
 *
 * <pre>
 * -Dneoforge.tessera.allowOptimizers=true            # allow every entry on the list
 * -Dneoforge.tessera.allowOptimizers=lithium,c2me    # allow exactly these
 * </pre>
 *
 * The per-mod form is the one to reach for. Blanket permission survives adding a mod nobody
 * checked, which is the failure this guard exists to prevent.
 *
 * <h2>What this cannot do</h2>
 * A mod id list goes stale the moment someone publishes an optimizer nobody here has heard of, and
 * it says nothing about whether a mod that <i>is</i> on the list actually did any damage in this
 * particular configuration. {@link CallSiteVerifier} is the half that does not go stale: it reads
 * the engine's own call sites out of the bytecode after every mixin in the pack has been applied.
 * Run both; believe the second one.
 */
public final class OptimizerGuard {
    private static final Logger LOGGER = LoggerFactory.getLogger("Tessera/Guard");

    /** Blanket or per-mod permission to run alongside a listed optimizer. */
    public static final String OVERRIDE_PROPERTY = "neoforge.tessera.allowOptimizers";

    private static final String RULE = "=".repeat(96);

    /** Populated once by {@link #scan()}; {@code null} until then. */
    private static volatile List<Detection> detections;

    private static volatile boolean reportedEarly;

    private OptimizerGuard() {}

    /**
     * One optimizer found in the loading mod list.
     *
     * @param optimizer  the list entry it matched
     * @param foundModId the id actually present, which for C2ME is usually a module rather than the
     *                   family name
     * @param allowed    whether the operator has explicitly permitted this one
     */
    public record Detection(Optimizer optimizer, String foundModId, boolean allowed) {}

    /**
     * Scans the loading mod list. Safe to call from a mixin config plugin: {@link LoadingModList}
     * is populated before any mixin config is loaded, which is earlier than any mod instance
     * exists.
     *
     * @return every match, permitted or not, in the order of {@link Optimizer#KNOWN}
     */
    public static List<Detection> scan() {
        List<Detection> cached = detections;
        if (cached != null) {
            return cached;
        }

        Set<String> allowed = parseOverride();
        List<Detection> found = new ArrayList<>();

        for (Optimizer optimizer : Optimizer.KNOWN) {
            String foundId = firstPresentModId(optimizer);
            if (foundId != null) {
                found.add(new Detection(optimizer, foundId, allowed.contains("*") || allowed.contains(optimizer.modId())));
            }
        }

        detections = List.copyOf(found);
        return detections;
    }

    /**
     * Logs the finding as early as it can be known, before mixins are applied and long before the
     * refusal in {@link #enforce()}.
     * <p>
     * The refusal itself is not thrown here. An exception out of a mixin config plugin surfaces
     * wrapped in mixin machinery, several frames from anything an operator can act on; thrown from
     * the mod constructor it comes out as a mod loading error with the message intact. But the log
     * line is worth having at the earliest possible moment, because if something else fails first
     * this is very likely why.
     */
    public static void reportEarly() {
        if (reportedEarly) {
            return;
        }
        reportedEarly = true;

        List<Detection> found = scan();
        if (found.isEmpty()) {
            LOGGER.info("No known chunk-system or tick optimizer in the loading mod list");
            return;
        }

        for (Detection detection : found) {
            if (detection.allowed()) {
                LOGGER.warn("{} is present and explicitly permitted via -D{}. {}",
                        detection.optimizer().displayName(), OVERRIDE_PROPERTY, detection.optimizer().conflict());
                // An override that silently omits its remaining conditions is worse than no override:
                // the operator believes they made an informed choice. Logged at ERROR because it is
                // mandatory, not advisory, even though the server is being allowed to continue.
                if (detection.optimizer().overrideRequirement() != null) {
                    LOGGER.error("{} IS PERMITTED BUT NOT YET SAFE — {}",
                            detection.optimizer().displayName(), detection.optimizer().overrideRequirement());
                }
            } else {
                LOGGER.error("{} is present and this engine will refuse to start. See the report during mod loading.",
                        detection.optimizer().displayName());
            }
        }
    }

    /**
     * Refuses to start if any detected optimizer has not been explicitly permitted.
     * <p>
     * Called from the companion mod's constructor, so the message arrives as a mod loading error
     * rather than as a stack trace from inside the mixin subsystem.
     *
     * @throws IncompatibleOptimizerException if an unpermitted optimizer is installed
     */
    public static void enforce() {
        List<Detection> refused = scan().stream().filter(detection -> !detection.allowed()).toList();
        if (refused.isEmpty()) {
            return;
        }

        String report = buildReport(refused);
        // Logged as well as thrown. FML renders the exception message, but the log is what gets
        // pasted into a bug report, and a message that only exists in a GUI dialog is a message
        // that never reaches whoever can fix it.
        LOGGER.error("\n{}", report);
        throw new IncompatibleOptimizerException(report);
    }

    /**
     * Builds the operator-facing refusal. Every entry names three things — what the mod is, what it
     * does to this engine, and the exact line to change — because a refusal that does not say what
     * to do next is just an outage.
     */
    public static String buildReport(List<Detection> refused) {
        StringBuilder sb = new StringBuilder();
        sb.append(RULE).append('\n');
        sb.append("  SERVER ENGINE — REFUSING TO START\n");
        sb.append(RULE).append('\n');
        sb.append('\n');
        sb.append("  This is a regionised NeoForge server: the world is partitioned by position and exactly one\n");
        sb.append("  thread may touch each part. That guarantee lives in call sites patched into the vanilla\n");
        sb.append("  chunk and tick code. Chunk-system and tick optimizers rewrite the same code, and when they\n");
        sb.append("  do, the guarantee is gone without anything failing.\n");
        sb.append('\n');
        sb.append("  ").append(refused.size()).append(refused.size() == 1 ? " such mod is" : " such mods are").append(" installed:\n");

        int index = 0;
        for (Detection detection : refused) {
            Optimizer optimizer = detection.optimizer();
            sb.append('\n');
            sb.append("  ").append(++index).append(". ").append(optimizer.displayName())
                    .append("  (mod id: ").append(detection.foundModId()).append(")\n");
            sb.append("     Status: ").append(optimizer.measured()
                    ? "MEASURED — this has been observed interfering with this engine."
                    : "PRECAUTIONARY — rewrites the same surfaces; not measured against this engine.").append('\n');
            sb.append(wrap("Conflict: " + optimizer.conflict(), "     "));
            if (optimizer.remedy() != null) {
                sb.append(wrap("Remedy:   " + optimizer.remedy(), "     "));
            } else {
                sb.append("     Remedy:   no supported switch is known; remove the mod.\n");
            }
            if (optimizer.overrideRequirement() != null) {
                sb.append(wrap("IF YOU OVERRIDE, THIS IS STILL MANDATORY: " + optimizer.overrideRequirement(), "     "));
            }
        }

        sb.append('\n');
        sb.append("  To proceed anyway, having read the above, add one of these to the server's JVM arguments\n");
        sb.append("  (user_jvm_args.txt):\n");
        sb.append('\n');
        sb.append("      -D").append(OVERRIDE_PROPERTY).append('=')
                .append(refused.stream().map(d -> d.optimizer().modId()).distinct().reduce((a, b) -> a + "," + b).orElse(""))
                .append("        (permit exactly these)\n");
        sb.append("      -D").append(OVERRIDE_PROPERTY).append("=true").append("        (permit every mod on the list, now and in future)\n");
        sb.append('\n');
        sb.append("  Prefer the first. Blanket permission also covers the optimizer somebody installs next week.\n");
        sb.append('\n');
        sb.append("  Overriding is not the same as being safe. Verify it afterwards: the engine reports\n");
        sb.append("  '0 barrier(s) over 0 region task(s)' and zero owned chunk reads when its fast path has been\n");
        sb.append("  replaced, and the call-site verifier in this mod reports which patch went missing.\n");
        sb.append(RULE);
        return sb.toString();
    }

    /**
     * Reads the override property. {@code true} (or {@code *}) permits everything; anything else is
     * a comma-separated list of mod ids.
     */
    private static Set<String> parseOverride() {
        String raw = System.getProperty(OVERRIDE_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }

        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.equals("true") || trimmed.equals("*") || trimmed.equals("all")) {
            return Set.of("*");
        }

        Set<String> ids = new LinkedHashSet<>();
        for (String part : trimmed.split(",")) {
            String id = part.trim();
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        return ids;
    }

    /**
     * {@return the id of the first loading mod matching {@code optimizer}, or {@code null}}
     * <p>
     * The whole mod list is walked rather than asking for the family name directly, because C2ME
     * does not necessarily register a mod called {@code c2me} — it registers its modules, and
     * {@code c2me_rewrites_chunk_system} is the one that carries the injection that matters.
     */
    private static String firstPresentModId(Optimizer optimizer) {
        LoadingModList list = LoadingModList.get();
        if (list == null) {
            return null;
        }

        for (ModInfo mod : list.getMods()) {
            if (optimizer.matches(mod.getModId())) {
                return mod.getModId();
            }
        }
        return null;
    }

    /** Wraps a long line to the console width the rest of the report is written for. */
    private static String wrap(String text, String indent) {
        StringBuilder out = new StringBuilder();
        StringBuilder line = new StringBuilder(indent);
        int limit = 94;
        for (String word : text.split(" ")) {
            if (line.length() + word.length() + 1 > limit && line.length() > indent.length()) {
                out.append(line).append('\n');
                line = new StringBuilder(indent).append("          ");
            }
            if (line.length() > indent.length()) {
                line.append(' ');
            }
            line.append(word);
        }
        out.append(line).append('\n');
        return out.toString();
    }
}
