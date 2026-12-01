package com.epicskydex.server_engine_1_21_1_neoforge.compat;

import com.epicskydex.server_engine_1_21_1_neoforge.guard.CallSiteVerifier;
import com.epicskydex.server_engine_1_21_1_neoforge.guard.OptimizerGuard;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.neoforged.fml.loading.LoadingModList;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Decides which compat shims apply, based on which mod is actually installed.
 * <p>
 * Every shim in this config injects into <i>another mod's</i> injected method, which means it is
 * declared {@code require = 1}: if the handler it targets is not found, the game must fail at class
 * load rather than continue with a shim that silently does nothing. That is the correct behaviour
 * when the mod is present and has changed, and the wrong behaviour when the mod is simply absent.
 * <p>
 * This plugin separates those two cases. A shim is applied only when the specific C2ME module it
 * targets is in the loading list; without that module the shim is skipped entirely and nothing is
 * required of it. With the module present, {@code require = 1} stays in force, so a C2ME update
 * that renames or removes a handler surfaces immediately and loudly — which is the whole point,
 * given that a silently inert shim is exactly how this engine previously spent a full run measuring
 * nothing.
 */
public final class C2MECompatMixinPlugin implements IMixinConfigPlugin {
    private static final Logger LOGGER = LoggerFactory.getLogger("Tessera/C2MECompat");

    private static final String MIXIN_PACKAGE = "com.epicskydex.server_engine_1_21_1_neoforge.mixin.compat.";

    private static final String WITNESS_MIXIN =
            "com.epicskydex.server_engine_1_21_1_neoforge.mixin.verify.MixinCallSiteWitness";

    /** Each shim against the C2ME module whose handler it targets. */
    private static final Map<String, String> REQUIRED_MODULE = Map.of(
            MIXIN_PACKAGE + "MixinC2MEEntityUnloadCatcher", "c2me_fixes_general_threading_issues",
            MIXIN_PACKAGE + "MixinC2MEChunkShortcut", "c2me_rewrites_chunk_system");

    /**
     * Whether the forked NeoForge that carries the engine is the one running. Resolved here rather
     * than later because the call-site witness has nothing to verify without it, and because a
     * companion mod dropped onto a stock server should say so once instead of reporting every
     * engine call site as missing.
     */
    private static final boolean ENGINE_PRESENT = enginePresent();

    private static boolean enginePresent() {
        try {
            Class.forName("net.neoforged.neoforge.tessera.Tessera", false,
                    C2MECompatMixinPlugin.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The earliest point at which the loading mod list is known. The optimizer guard only logs from
     * here; the refusal itself is thrown from the mod constructor, where the message survives
     * intact.
     */
    @Override
    public void onLoad(String mixinPackage) {
        OptimizerGuard.reportEarly();
        if (!ENGINE_PRESENT) {
            LOGGER.warn("net.neoforged.neoforge.tessera.Tessera is not on the classpath. This is stock "
                    + "NeoForge, not the engine fork — call-site verification is skipped and nothing this mod "
                    + "protects is present to protect.");
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.equals(WITNESS_MIXIN)) {
            return ENGINE_PRESENT;
        }

        String module = REQUIRED_MODULE.get(mixinClassName);
        if (module == null) {
            return true;
        }

        boolean present = LoadingModList.get().getModFileById(module) != null;
        LOGGER.info("{} {} (targets {}): C2ME module '{}' is {}",
                present ? "Applying" : "Skipping",
                mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1),
                targetClassName, module, present ? "present" : "absent");
        return present;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    /**
     * Where the post-mixin bytecode check happens.
     * <p>
     * Mixin hands over the target node after applying a mixin to it, which is the one place a mod
     * can read the bytecode that is actually about to be defined rather than the bytes on disk. The
     * witness mixin exists solely to make the classes carrying engine call sites pass through here.
     * <p>
     * Anything thrown from this method fails class definition, which would turn a diagnostic into
     * an unexplained crash inside the mixin subsystem. The verifier therefore records and reports;
     * the refusal happens later, at {@code ServerAboutToStartEvent}.
     */
    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (!ENGINE_PRESENT) {
            return;
        }
        try {
            CallSiteVerifier.verify(targetClassName.replace('.', '/'), targetClass);
        } catch (Throwable t) {
            LOGGER.error("Call-site verification of {} failed; treating it as unverified rather than "
                    + "failing class definition", targetClassName, t);
        }
    }
}
