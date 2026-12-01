package com.epicskydex.server_engine_1_21_1_neoforge.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Tests the post-mixin call-site check against synthetic classes shaped like the three states this
 * engine has actually been found in.
 *
 * <h2>Why these three cases</h2>
 * Each one is a measured incident, not a hypothetical. Lithium replaced
 * {@code ServerChunkCache.getChunk} with an {@code @Overwrite}, deleting the ownership fast path
 * outright — {@link #reportsADeletedCallSite()}. C2ME injected a cancellable handler at the head of
 * the same method, leaving the fast path present but unreachable —
 * {@link #reportsAHeadInjectionAheadOfTheCallSite()}. And the state everyone assumes they are in,
 * where the patch is simply there — {@link #acceptsAnIntactCallSite()}.
 * <p>
 * The middle case is the one that justifies the whole design. A check that only asked "is the
 * instruction present" would pass on C2ME's shortcut, and that shortcut cost this project weeks of
 * measuring nothing.
 */
class CallSiteVerifierTest {
    private static final String OWNER = "net/minecraft/server/level/ServerChunkCache";
    private static final String ENGINE = "net/neoforged/neoforge/tessera/Tessera";

    private static final ProtectedCallSite SITE = new ProtectedCallSite(
            OWNER, "getChunk", ENGINE, "ownsChunk",
            ProtectedCallSite.Severity.FATAL, "the region-ownership fast path");

    @Test
    @DisplayName("an intact call site produces no findings")
    void acceptsAnIntactCallSite() {
        ClassNode node = classWith(method("getChunk", engineCall(), new InsnNode(Opcodes.RETURN)));

        assertEquals(List.of(), CallSiteVerifier.analyse(SITE, node));
    }

    @Test
    @DisplayName("an @Overwrite that drops the engine call is reported as deleted and is fatal")
    void reportsADeletedCallSite() {
        // What Lithium's world.chunk_access mixin leaves behind: the method still exists with the
        // same name and signature, and none of the engine's code is in it.
        ClassNode node = classWith(method("getChunk",
                new MethodInsnNode(Opcodes.INVOKEVIRTUAL, OWNER, "getChunkOffThread", "()V", false),
                new InsnNode(Opcodes.RETURN)));

        List<CallSiteVerifier.Finding> findings = CallSiteVerifier.analyse(SITE, node);

        assertEquals(1, findings.size());
        assertEquals(CallSiteVerifier.Kind.DELETED, findings.get(0).kind());
        assertTrue(findings.get(0).fatal(), "a deleted FATAL call site must stop the server");
    }

    @Test
    @DisplayName("a mixin handler injected ahead of the call site is reported as a possible bypass")
    void reportsAHeadInjectionAheadOfTheCallSite() {
        // What C2ME's shortcutGetChunk leaves behind: the engine's call is still in the method, so a
        // presence check passes, but the handler above it can cancel and return first.
        ClassNode node = classWith(method("getChunk",
                new MethodInsnNode(Opcodes.INVOKEVIRTUAL, OWNER,
                        "handler$zhf000$c2me_rewrites_chunk_system$shortcutGetChunk", "()V", false),
                engineCall(),
                new InsnNode(Opcodes.RETURN)));

        List<CallSiteVerifier.Finding> findings = CallSiteVerifier.analyse(SITE, node);

        assertEquals(1, findings.size());
        assertEquals(CallSiteVerifier.Kind.BYPASSED, findings.get(0).kind());
        assertTrue(findings.get(0).detail().contains("shortcutGetChunk"),
                "the report has to name the handler, or nobody can find it");
        assertTrue(findings.get(0).fatal() == false, "a bypass is a warning; head injection is not by itself wrong");
    }

    @Test
    @DisplayName("this mod's own shims are not reported as interference")
    void ignoresOurOwnHandlers() {
        // The compat shims deliberately inject at the head of other mods' handlers. Reporting our
        // own work would train whoever reads this output to ignore it.
        ClassNode node = classWith(method("getChunk",
                new MethodInsnNode(Opcodes.INVOKEVIRTUAL, OWNER,
                        "handler$zzz000$serverengine$reclaimOwnedRead", "()V", false),
                engineCall(),
                new InsnNode(Opcodes.RETURN)));

        assertEquals(List.of(), CallSiteVerifier.analyse(SITE, node));
    }

    @Test
    @DisplayName("a handler after the call site is not a bypass")
    void ignoresInjectionsBelowTheCallSite() {
        // Only what runs before the call can stop it running. A TAIL injection cannot.
        ClassNode node = classWith(method("getChunk",
                engineCall(),
                new MethodInsnNode(Opcodes.INVOKEVIRTUAL, OWNER, "handler$abc000$someMod$onReturn", "()V", false),
                new InsnNode(Opcodes.RETURN)));

        assertEquals(List.of(), CallSiteVerifier.analyse(SITE, node));
    }

    @Test
    @DisplayName("one overload carrying the call is enough")
    void acceptsTheCallOnAnyOverload() {
        // ServerChunkCache has several methods named getChunk; only the four-argument one ever had
        // the patch. Requiring every overload to carry it would fail on an untouched server.
        ClassNode node = classWith(
                method("getChunk", new InsnNode(Opcodes.RETURN)),
                method("getChunk", engineCall(), new InsnNode(Opcodes.RETURN)));

        assertEquals(List.of(), CallSiteVerifier.analyse(SITE, node));
    }

    @Test
    @DisplayName("a class with no such method at all is reported, not silently passed")
    void reportsAMissingMethod() {
        ClassNode node = classWith(method("somethingElse", new InsnNode(Opcodes.RETURN)));

        List<CallSiteVerifier.Finding> findings = CallSiteVerifier.analyse(SITE, node);

        assertEquals(1, findings.size());
        assertEquals(CallSiteVerifier.Kind.METHOD_MISSING, findings.get(0).kind());
        assertTrue(findings.get(0).fatal());
    }

    @Test
    @DisplayName("every declared call site names a class the witness mixin actually targets")
    void everyProtectedClassIsWitnessed() throws java.io.IOException {
        // The verifier only ever sees classes the witness mixin targets. A call site declared on a
        // class nobody targets would sit at "not verified" forever and read as a pass, which is the
        // failure mode this whole feature exists to remove.
        //
        // Read out of the mixin's source rather than restated here. The first version of this test
        // kept its own copy of the target list, which made it a second place maintaining the same
        // fact — and the two agreed right up until a call site was added to one of them. The mixin
        // cannot be reflected on in a unit test (its targets are Minecraft classes that are not on
        // this classpath), so the source is the closest thing to the single fact.
        List<String> witnessed = witnessedClasses();
        assertTrue(witnessed.size() >= 8, "the scan found " + witnessed.size() + " targets, so it is not reading the mixin");

        for (String owner : ProtectedCallSite.ownerClasses()) {
            assertTrue(witnessed.contains(owner),
                    owner + " carries a protected call site but MixinCallSiteWitness does not target it");
        }
    }

    /**
     * {@return the internal names {@code MixinCallSiteWitness} targets, read from its source}
     * <p>
     * Both forms count: {@code Foo.class} entries in the annotation's value, resolved through the
     * file's imports, and {@code targets = "..."} strings for the inner classes that cannot be
     * named as a class literal.
     */
    private static List<String> witnessedClasses() throws java.io.IOException {
        java.nio.file.Path source = java.nio.file.Path.of(
                "src/main/java/com/epicskydex/server_engine_1_21_1_neoforge/mixin/verify/MixinCallSiteWitness.java");
        assertTrue(java.nio.file.Files.isRegularFile(source), "witness mixin source at " + source.toAbsolutePath());

        String text = java.nio.file.Files.readString(source);
        java.util.Map<String, String> imports = new java.util.HashMap<>();
        java.util.regex.Matcher importMatcher = java.util.regex.Pattern
                .compile("^import\\s+([\\w.]+)\\.(\\w+);", java.util.regex.Pattern.MULTILINE).matcher(text);
        while (importMatcher.find()) {
            imports.put(importMatcher.group(2), (importMatcher.group(1) + "." + importMatcher.group(2)).replace('.', '/'));
        }

        // The annotation only, so that a class named in a javadoc link does not count as a target.
        int annotation = text.indexOf("@Mixin(");
        String body = text.substring(annotation, text.indexOf(')', text.lastIndexOf("priority")));

        List<String> witnessed = new java.util.ArrayList<>();
        java.util.regex.Matcher literals = java.util.regex.Pattern.compile("(\\w+)\\.class").matcher(body);
        while (literals.find()) {
            String resolved = imports.get(literals.group(1));
            assertTrue(resolved != null, literals.group(1) + ".class is targeted but not imported");
            witnessed.add(resolved);
        }

        java.util.regex.Matcher targets = java.util.regex.Pattern.compile("\"([\\w.$]+)\"").matcher(body);
        while (targets.find()) {
            witnessed.add(targets.group(1).replace('.', '/'));
        }

        return witnessed;
    }

    // --- helpers -------------------------------------------------------------------------------

    private static MethodInsnNode engineCall() {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, ENGINE, "ownsChunk",
                "(Lnet/minecraft/world/level/Level;II)Z", false);
    }

    private static MethodNode method(String name, org.objectweb.asm.tree.AbstractInsnNode... instructions) {
        MethodNode method = new MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, name, "()V", null, null);
        for (org.objectweb.asm.tree.AbstractInsnNode instruction : instructions) {
            method.instructions.add(instruction);
        }
        return method;
    }

    private static ClassNode classWith(MethodNode... methods) {
        ClassNode node = new ClassNode(Opcodes.ASM9);
        node.name = OWNER;
        node.methods.addAll(List.of(methods));
        return node;
    }
}
