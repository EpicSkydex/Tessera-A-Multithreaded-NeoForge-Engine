/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.neoforge.unittest;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Fails the build when a patch changes the shape of a Minecraft field.
 *
 * <h2>Why this exists</h2>
 * There are no private fields in a world with mixins. {@code @Shadow} and {@code @Accessor} reach
 * anything, and they match on the <i>descriptor</i> — so widening
 * {@code private final Int2ObjectMap<TrackedEntity> entityMap} to {@code Map<Integer, TrackedEntity>}
 * is not an internal detail, it is a hard crash at class load in every mod that reads it. That is
 * not hypothetical: it is what a modpack found in this fork's own {@code ChunkMap} change, in
 * Create: Steam 'n' Rails and again in Powergrid, forty seconds into a boot.
 * <p>
 * The mistake was not the edit. The mistake was believing a claim about compatibility that nothing
 * checked. Every other slice froze the field shapes it touched and asserted them; the one that
 * reasoned "private, therefore safe" is the one that broke. So the reasoning is replaced by a test
 * that reads the patches themselves and cannot be talked round.
 *
 * <h2>What counts as a change</h2>
 * The <b>erased</b> type and the modifiers, because that is what a descriptor is made of. NeoForge
 * legitimately re-generifies vanilla fields — {@code Int2ObjectMap<EnderDragonPart>} becomes
 * {@code Int2ObjectMap<PartEntity<?>>} — and those erase identically, so they pass. A change from
 * {@code Int2ObjectMap} to {@code Map} does not, and neither does {@code protected} becoming
 * {@code private}.
 *
 * <h2>The allowlist</h2>
 * A deliberate break is still allowed; it just has to be written down here, where the next person
 * sees the reason next to the risk. An empty allowlist is the goal, not the rule.
 */
public class PatchedFieldSignatureTest {
    /**
     * Field shape changes that are accepted, with the reason. Keyed {@code Class#field}.
     * <p>
     * Everything in here is upstream NeoForge's own doing, verified by checking that the patch file
     * existed before this fork's first commit. None of it is ours, and nothing of ours belongs here:
     * anything added should carry an argument for why no mod can be reading that field, and "it is
     * private" is not that argument.
     */
    private static final Map<String, String> ACCEPTED_CHANGES = Map.of(
            "BlockColors#blockColors", "upstream NeoForge, present before this fork's first commit (verified against 127d502d9)",
            "ItemColors#itemColors", "upstream NeoForge, present before this fork's first commit (verified against 127d502d9)",
            "KeyMapping#MAP", "upstream NeoForge, present before this fork's first commit (verified against 127d502d9)",
            "ParticleEngine#providers", "upstream NeoForge, present before this fork's first commit (verified against 127d502d9)",
            "AttributeSupplier#builder", "upstream NeoForge, present before this fork's first commit (verified against 127d502d9)",
            "Structure#settings", "upstream NeoForge, present before this fork's first commit (verified against 127d502d9)");

    /**
     * A field declaration in patched Java source.
     *
     * <h2>What it has to catch, and what it must not</h2>
     * Package-private fields count. {@code ServerLevel.dragonParts} and {@code navigatingMobs} carry
     * no access modifier at all, and a first version of this pattern that demanded one walked
     * straight past two fields this fork had already changed the type of. So the access modifier is
     * optional and the requirement is instead <i>at least one</i> modifier keyword.
     * <p>
     * That alone would start matching local variables like {@code final BlockState state = ...}, so
     * the indentation carries the rest: Minecraft's formatted source puts fields at four spaces, or
     * eight inside a nested class, and statements deeper. It is a heuristic, and the limit is worth
     * naming — a field with no modifiers whatsoever is invisible to this scanner. There are
     * vanishingly few, and the alternative is a pattern that reports every local variable and is
     * therefore switched off within a week.
     */
    private static final Pattern FIELD = Pattern.compile(
            "^ {4}(?: {4})?(?<mods>(?:(?:public|protected|private|static|final|transient|volatile)\\s+)+)"
                    + "(?<type>.+?)\\s+(?<name>\\w+)\\s*(?:=|;)");

    private record FieldShape(String modifiers, String erasedType) {}

    /**
     * {@return the fork's root, found by walking up from wherever the test happens to run}
     */
    private static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath();
        while (candidate != null) {
            if (Files.isDirectory(candidate.resolve("patches")) && Files.isDirectory(candidate.resolve("projects"))) {
                return candidate;
            }

            candidate = candidate.getParent();
        }

        throw new IllegalStateException("Could not find the fork root from " + Path.of("").toAbsolutePath());
    }

    /** Strips generics and whitespace, leaving what the descriptor is actually built from. */
    private static String erase(String type) {
        int generics = type.indexOf('<');
        String raw = generics < 0 ? type : type.substring(0, generics) + type.substring(type.lastIndexOf('>') + 1);
        raw = raw.replaceAll("\\s+", "");

        // A simple name and a fully qualified one describe the same field only if the simple name is
        // the tail of the qualified one. Comparing tails keeps `java.util.Map` and `Map` equal while
        // still separating `Map` from `Int2ObjectMap`.
        int lastDot = raw.lastIndexOf('.');
        return lastDot < 0 ? raw : raw.substring(lastDot + 1);
    }

    private static Map<String, FieldShape> fieldsIn(List<String> lines) {
        Map<String, FieldShape> fields = new LinkedHashMap<>();
        for (String line : lines) {
            Matcher matcher = FIELD.matcher(line);
            if (matcher.find()) {
                fields.put(matcher.group("name"), new FieldShape(
                        matcher.group("mods").replaceAll("\\s+", " ").trim(),
                        erase(matcher.group("type"))));
            }
        }

        return fields;
    }

    @Test
    void noPatchChangesTheShapeOfAVanillaField() throws IOException {
        Path patches = repositoryRoot().resolve("patches");
        assertThat(Files.isDirectory(patches)).as("patches directory at %s", patches).isTrue();

        List<String> problems = new ArrayList<>();
        int patchesScanned = 0;

        try (Stream<Path> walk = Files.walk(patches)) {
            List<Path> files = walk.filter(p -> p.toString().endsWith(".java.patch")).sorted().toList();
            for (Path file : files) {
                patchesScanned++;
                problems.addAll(inspect(file));
            }
        }

        assertThat(patchesScanned).as("the scan actually found patches to read").isPositive();
        assertThat(problems)
                .as("patched fields whose shape no longer matches vanilla's - every one of these is a "
                        + "NoSuchFieldError or an InvalidAccessorException in somebody else's modpack")
                .isEmpty();
    }

    private static List<String> inspect(Path patchFile) throws IOException {
        String className = patchFile.getFileName().toString().replace(".java.patch", "");

        List<String> removed = new ArrayList<>();
        List<String> added = new ArrayList<>();
        for (String line : Files.readAllLines(patchFile)) {
            if (line.startsWith("---") || line.startsWith("+++") || line.startsWith("@@")) {
                continue;
            }

            if (line.startsWith("-")) {
                removed.add(line.substring(1));
            } else if (line.startsWith("+")) {
                added.add(line.substring(1));
            }
        }

        Map<String, FieldShape> before = fieldsIn(removed);
        Map<String, FieldShape> after = fieldsIn(added);

        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, FieldShape> entry : before.entrySet()) {
            String name = entry.getKey();
            String key = className + "#" + name;
            if (ACCEPTED_CHANGES.containsKey(key)) {
                continue;
            }

            FieldShape vanilla = entry.getValue();
            FieldShape patched = after.get(name);

            if (patched == null) {
                // The declaration was removed and not reintroduced. Either the field is gone, or the
                // patch merely reformatted around it - the latter shows up as a removal with no
                // matching addition only when something really did change.
                problems.add(key + ": declaration removed (was '" + vanilla.modifiers() + " " + vanilla.erasedType() + "')");
                continue;
            }

            if (!vanilla.erasedType().equals(patched.erasedType())) {
                problems.add(key + ": type " + vanilla.erasedType() + " -> " + patched.erasedType()
                        + " (descriptor change; @Shadow and @Accessor match on this)");
            }

            if (!vanilla.modifiers().equals(patched.modifiers())) {
                problems.add(key + ": modifiers '" + vanilla.modifiers() + "' -> '" + patched.modifiers() + "'");
            }
        }

        return problems;
    }

    /**
     * The scanner has to be able to see a break, or its silence means nothing.
     */
    @Test
    void theScannerRecognisesADescriptorChange() {
        Map<String, FieldShape> before = fieldsIn(List.of(
                "    private final Int2ObjectMap<ChunkMap.TrackedEntity> entityMap = new Int2ObjectOpenHashMap<>();",
                "    protected int randValue = RandomSource.create().nextInt();",
                "    final Int2ObjectMap<EnderDragonPart> dragonParts = new Int2ObjectOpenHashMap<>();"));

        Map<String, FieldShape> after = fieldsIn(List.of(
                "    private final java.util.Map<Integer, ChunkMap.TrackedEntity> entityMap = new java.util.concurrent.ConcurrentHashMap<>();",
                "    protected int randValue = RandomSource.create().nextInt();",
                "    final Int2ObjectMap<net.neoforged.neoforge.entity.PartEntity<?>> dragonParts = new Int2ObjectOpenHashMap<>();"));

        assertThat(before.get("entityMap").erasedType()).isEqualTo("Int2ObjectMap");
        assertThat(after.get("entityMap").erasedType()).as("the break is visible").isEqualTo("Map");

        assertThat(after.get("randValue")).as("an untouched field is untouched").isEqualTo(before.get("randValue"));

        assertThat(after.get("dragonParts").erasedType())
                .as("re-generifying is not a descriptor change and must not be reported")
                .isEqualTo(before.get("dragonParts").erasedType());
    }

    /**
     * A field declaration must not be confused with a local variable or a method.
     */
    @Test
    void theScannerDoesNotMistakeStatementsForFields() {
        Map<String, FieldShape> fields = fieldsIn(List.of(
                "        int i = this.randValue >> 2;",
                "            final BlockState blockstate = this.getBlockState(pos);",
                "    public void addBlockEntityTicker(TickingBlockEntity p_151526_) {",
                "        for (Entity entity : this.active.values()) {",
                "    private final List<TickingBlockEntity> pendingBlockEntityTickers = Lists.newArrayList();",
                "    final Int2ObjectMap<EnderDragonPart> dragonParts = new Int2ObjectOpenHashMap<>();",
                "    volatile boolean isUpdatingNavigations;"));

        assertThat(fields.keySet())
                .as("package-private fields count, statements do not")
                .containsExactly("pendingBlockEntityTickers", "dragonParts", "isUpdatingNavigations");
    }

    /**
     * Guards the allowlist itself: an entry without a reason is not a decision, it is a shrug.
     */
    @Test
    void everyAcceptedChangeCarriesAReason() {
        Set<Map.Entry<String, String>> entries = ACCEPTED_CHANGES.entrySet();
        for (Map.Entry<String, String> entry : entries) {
            assertThat(entry.getValue())
                    .as("reason for %s", entry.getKey())
                    .isNotBlank()
                    .doesNotContainIgnoringCase("private");
        }
    }
}
