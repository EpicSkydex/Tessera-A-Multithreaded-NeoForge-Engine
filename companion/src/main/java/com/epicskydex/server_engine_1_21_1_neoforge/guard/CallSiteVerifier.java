package com.epicskydex.server_engine_1_21_1_neoforge.guard;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks that the engine's own call sites are still in the bytecode after every mixin in the pack
 * has been applied.
 *
 * <h2>Why this is worth more than the blacklist</h2>
 * A mod id list answers "is a mod I have heard of installed". This answers "is the code that makes
 * this engine safe still there", which is the question that actually matters and the one nobody
 * could answer for weeks at a time. Both incidents that cost this project real time were silent:
 * Lithium replaced {@code ServerChunkCache.getChunk} wholesale and nothing failed, and C2ME jumped
 * over the same method's body and nothing failed. In each case the only symptom was a counter
 * reading zero, and a counter reading zero looks exactly like an idle server.
 * <p>
 * Blacklists go stale. This does not: it would have named both mods at the moment they loaded, and
 * it will name the next one without anyone updating a list.
 *
 * <h2>Where the bytecode comes from</h2>
 * From Mixin itself. {@link org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin#postApply}
 * is handed the target {@link ClassNode} <i>after</i> a mixin has been applied to it, so the
 * companion mod declares one do-nothing mixin per protected class purely to be given that node —
 * see {@code mixin.verify}. Those mixins carry a very high priority so they apply last and the node
 * we are shown has everyone else's work already in it.
 * <p>
 * This is deliberately not done by re-running the mixin transformer over the class bytes, which is
 * the other way to get post-mixin bytecode. That re-applies every mixin to a target Mixin has
 * already finished with, and the cost of being wrong about whether that is safe is paid by the
 * running server rather than by this check.
 *
 * <h2>Two failure modes, two checks</h2>
 * <ol>
 *   <li><b>Deleted.</b> The required invocation is not in the method at all — an {@code @Overwrite}
 *       or an equivalent rewrite. Reported at the site's declared severity.</li>
 *   <li><b>Bypassed.</b> The invocation is still there but something injected at the head of the
 *       method can return before reaching it. The call survives, so a presence check alone passes
 *       while the code never runs — which is precisely what C2ME's shortcut did. Reported as a
 *       warning naming the injected handler, because a head injection is not by itself wrong; two
 *       of this mod's own shims are head injections.</li>
 * </ol>
 */
public final class CallSiteVerifier {
    private static final Logger LOGGER = LoggerFactory.getLogger("Tessera/CallSites");

    /** Lets a server start despite a FATAL finding, for someone deliberately testing that state. */
    public static final String OVERRIDE_PROPERTY = "neoforge.tessera.allowBrokenCallSites";

    /**
     * Name prefixes Mixin gives to the handler methods it merges into a target class. An
     * invocation of one of these inside a protected method is another mod's code running there.
     */
    private static final List<String> INJECTED_PREFIXES = List.of(
            "handler$", "redirect$", "modify$", "wrapOperation$", "wrapMethod$", "cancellable$", "localvar$");

    private static final List<Finding> FINDINGS = new CopyOnWriteArrayList<>();
    private static final Set<String> VERIFIED_CLASSES = new LinkedHashSet<>();

    private CallSiteVerifier() {}

    /**
     * One thing found wrong with one call site.
     *
     * @param site    the call site the finding is about
     * @param kind    what is wrong
     * @param detail  the specifics — the injected handler's name, for a bypass
     */
    public record Finding(ProtectedCallSite site, Kind kind, String detail) {
        /**
         * {@return whether this finding should stop the server}
         * <p>
         * A method that has vanished entirely counts the same as one that kept its name and lost
         * the call: in both cases the patched code is not what runs. It is only the bypass case
         * that does not stop the server, because a head injection is legitimate — two of this mod's
         * own shims are head injections — and only the counters can say whether it actually
         * intercepts anything.
         */
        public boolean fatal() {
            return (kind == Kind.DELETED || kind == Kind.METHOD_MISSING)
                    && site.severity() == ProtectedCallSite.Severity.FATAL;
        }
    }

    /** What kind of damage was found. */
    public enum Kind {
        /** The method exists but the engine call is not in it. */
        DELETED,
        /** No method of that name exists on the class at all. */
        METHOD_MISSING,
        /** The engine call is present but something injected ahead of it can return first. */
        BYPASSED
    }

    /**
     * Verifies every protected call site declared on {@code internalClassName} against the
     * post-mixin node. Called from the mixin config plugin.
     *
     * @param internalClassName the class being verified, with {@code /} separators
     * @param node              the class as Mixin is about to write it
     */
    public static void verify(String internalClassName, ClassNode node) {
        List<ProtectedCallSite> sites = ProtectedCallSite.forClass(internalClassName);
        if (sites.isEmpty()) {
            return;
        }

        synchronized (VERIFIED_CLASSES) {
            if (!VERIFIED_CLASSES.add(internalClassName)) {
                // A class can be handed to postApply once per mixin applied to it. The first pass is
                // the one after our own high-priority mixin; repeating the work would only produce
                // duplicate findings.
                return;
            }
        }

        for (ProtectedCallSite site : sites) {
            for (Finding finding : analyse(site, node)) {
                FINDINGS.add(finding);
                log(finding);
            }
        }
    }

    /**
     * Analyses one call site against one class node and returns what is wrong with it.
     * <p>
     * Pure: it reads the node and nothing else, records nothing, and logs nothing. That is what
     * makes the check testable against a synthetic class rather than only against a running server
     * with the right mods installed — which for this project has historically meant a fourteen
     * minute load run to find out whether a detector fires.
     *
     * @return the findings, empty when the call site is intact and unobstructed
     */
    public static List<Finding> analyse(ProtectedCallSite site, ClassNode node) {
        List<MethodNode> candidates = node.methods.stream()
                .filter(method -> method.name.equals(site.methodName()))
                .filter(method -> method.instructions != null && method.instructions.size() > 0)
                .toList();

        if (candidates.isEmpty()) {
            return List.of(new Finding(site, Kind.METHOD_MISSING,
                    "no method named " + site.methodName() + " with a body remains on the class"));
        }

        // One overload carrying the call is enough; the others are vanilla's own overloads that
        // never had it. Only if none of them do has the patch actually been removed.
        MethodNode carrier = null;
        int callIndex = -1;
        for (MethodNode method : candidates) {
            int index = indexOfEngineCall(method, site);
            if (index >= 0) {
                carrier = method;
                callIndex = index;
                break;
            }
        }

        if (carrier == null) {
            return List.of(new Finding(site, Kind.DELETED,
                    "no invocation of " + site.requiredCall() + " in any of the "
                            + candidates.size() + " method(s) named " + site.methodName()));
        }

        List<Finding> findings = new ArrayList<>();
        for (String injected : injectedHandlersBefore(carrier, callIndex)) {
            findings.add(new Finding(site, Kind.BYPASSED, injected));
        }
        return findings;
    }

    /** {@return the instruction index of the engine call in {@code method}, or -1} */
    private static int indexOfEngineCall(MethodNode method, ProtectedCallSite site) {
        int index = 0;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode call
                    && call.owner.equals(site.requiredOwner())
                    && call.name.equals(site.requiredName())) {
                return index;
            }
            index++;
        }
        return -1;
    }

    /**
     * {@return the names of injected handlers invoked before instruction {@code limit}}
     * <p>
     * Only calls on the target class itself count. Mixin merges a handler into the class it injects
     * into, so a foreign handler running here is an {@code INVOKE} whose owner is this class and
     * whose name carries one of Mixin's generated prefixes. Handlers belonging to this mod are
     * excluded — the shims deliberately inject at the head of other mods' handlers, and reporting
     * our own work as interference would train whoever reads this to ignore it.
     */
    private static List<String> injectedHandlersBefore(MethodNode method, int limit) {
        List<String> injected = new ArrayList<>();
        int index = 0;
        for (AbstractInsnNode insn : method.instructions) {
            if (index++ >= limit) {
                break;
            }
            if (insn instanceof MethodInsnNode call && isInjectedHandler(call.name) && !isOurs(call.name)) {
                injected.add(call.name);
            }
        }
        return injected;
    }

    private static boolean isInjectedHandler(String methodName) {
        for (String prefix : INJECTED_PREFIXES) {
            if (methodName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOurs(String handlerName) {
        return handlerName.contains("serverengine$") || handlerName.contains("server_engine_1_21_1_neoforge");
    }

    private static void log(Finding finding) {
        ProtectedCallSite site = finding.site();
        switch (finding.kind()) {
            case DELETED, METHOD_MISSING -> {
                String message = "{}.{} no longer calls {} — {}. This is {}.";
                Object[] args = {
                        site.simpleOwner(), site.methodName(), site.requiredCall(), finding.detail(),
                        site.severity() == ProtectedCallSite.Severity.FATAL ? "fatal" : "a degraded measurement"
                };
                if (finding.fatal()) {
                    LOGGER.error(message, args);
                } else {
                    LOGGER.warn(message, args);
                }
            }
            case BYPASSED -> LOGGER.warn(
                    "{}.{} still calls {}, but '{}' is injected ahead of it and may return first. "
                            + "The call site is intact and might never execute — check the counters, not the bytecode.",
                    site.simpleOwner(), site.methodName(), site.requiredCall(), finding.detail());
        }
    }

    /** {@return every finding so far} */
    public static List<Finding> findings() {
        return List.copyOf(FINDINGS);
    }

    /** {@return the classes that have been verified} */
    public static Set<String> verifiedClasses() {
        synchronized (VERIFIED_CLASSES) {
            return Set.copyOf(VERIFIED_CLASSES);
        }
    }

    /**
     * {@return a short line for the live monitor and the boot summary}
     */
    public static String statusLine() {
        if (VERIFIED_CLASSES.isEmpty()) {
            return "not run";
        }
        long fatal = FINDINGS.stream().filter(Finding::fatal).count();
        long bypassed = FINDINGS.stream().filter(f -> f.kind() == Kind.BYPASSED).count();
        long other = FINDINGS.size() - fatal - bypassed;
        if (FINDINGS.isEmpty()) {
            return ProtectedCallSite.ALL.size() + " call site(s) intact";
        }
        return ProtectedCallSite.ALL.size() + " checked: " + fatal + " deleted, " + bypassed + " bypassed"
                + (other > 0 ? ", " + other + " degraded" : "");
    }

    /**
     * Prints the verdict and refuses to start if a load-bearing call site has been removed.
     * <p>
     * Refusing rather than warning, for the same reason the whole check exists: an engine whose
     * ownership fast path has been deleted does not fail, it silently stops enforcing anything, and
     * a server that silently stops enforcing anything is worse than one that will not boot.
     *
     * @throws IncompatibleOptimizerException if a FATAL call site was deleted and no override is set
     */
    public static void enforce() {
        if (VERIFIED_CLASSES.isEmpty()) {
            LOGGER.warn("Call-site verification never ran. Either this is not the forked NeoForge, or the "
                    + "verification mixins did not apply — in both cases nothing here has been checked.");
            return;
        }

        LOGGER.info("Call-site verification: {} across {} class(es)", statusLine(), VERIFIED_CLASSES.size());

        List<Finding> fatal = FINDINGS.stream().filter(Finding::fatal).toList();
        if (fatal.isEmpty()) {
            return;
        }

        StringBuilder sb = new StringBuilder();
        String rule = "=".repeat(96);
        sb.append(rule).append('\n');
        sb.append("  SERVER ENGINE — A LOAD-BEARING CALL SITE IS MISSING FROM THE BYTECODE\n");
        sb.append(rule).append('\n');
        sb.append('\n');
        sb.append("  These call sites were compiled into the server and are not in the class that got loaded.\n");
        sb.append("  Something rewrote the method after the patch was applied. The server would run; it would\n");
        sb.append("  simply not enforce ownership on these paths, and nothing would report that.\n");
        for (Finding finding : fatal) {
            sb.append('\n');
            sb.append("  * ").append(finding.site().simpleOwner()).append('.').append(finding.site().methodName())
                    .append("  ->  ").append(finding.site().requiredCall()).append('\n');
            sb.append("      ").append(finding.detail()).append('\n');
            sb.append("      What it does: ").append(finding.site().what()).append('\n');
        }
        sb.append('\n');
        sb.append("  Find the mixin responsible: the boot log lists every mixin applied to these classes.\n");
        sb.append("  Known culprits and their supported switches are listed by the optimizer guard.\n");
        sb.append('\n');
        sb.append("  To start anyway: -D").append(OVERRIDE_PROPERTY).append("=true\n");
        sb.append(rule);

        String report = sb.toString();
        LOGGER.error("\n{}", report);

        if (Boolean.getBoolean(OVERRIDE_PROPERTY)) {
            LOGGER.error("Starting regardless, because -D{}=true is set. Ownership is not enforced on the paths above.",
                    OVERRIDE_PROPERTY);
            return;
        }
        throw new IncompatibleOptimizerException(report);
    }
}
