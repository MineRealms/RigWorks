package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.AssimpLoader;
import cn.minerealms.assimploader.workbench.io.WorkbenchProjectStore;
import cn.minerealms.rigworks.character.core.CharacterVisualConfig;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.UUID;

/** Explicit offline authoring step; resulting packages use the existing Workbench importer. */
public final class UnityWorkerPackageCli {
    private static final long MAX_MODEL_BYTES = 1024L * 1024 * 1024;
    private static final int MAX_REPORT_BYTES = 8 * 1024 * 1024;

    private UnityWorkerPackageCli() {}

    public static void main(String[] args) throws IOException {
        var values = new LinkedHashMap<String, String>();
        for (int index = 0; index < args.length; index += 2) {
            if (index + 1 >= args.length || !java.util.Set.of("--source", "--output").contains(args[index])
                    || values.putIfAbsent(args[index], args[index + 1]) != null)
                throw new IllegalArgumentException("Usage: --source worker-output-directory --output new-avatar.rig.zip");
        }
        if (values.size() != 2) throw new IllegalArgumentException("Both --source and --output are required");
        Path source = Path.of(values.get("--source")).toAbsolutePath().normalize();
        Path output = Path.of(values.get("--output")).toAbsolutePath().normalize();
        try {
            build(source, output);
            System.out.println("Unity avatar package: " + output);
            System.out.println("Offline package round trip passed; Minecraft actions, equipment and physics remain unverified.");
        } catch (IOException | RuntimeException failure) {
            AssimpLoader.LOGGER.error("Unity avatar packaging failed source={} output={}", source, output, failure);
            throw failure;
        }
    }

    public static void build(Path source, Path output) throws IOException {
        source = source.toAbsolutePath().normalize();
        output = output.toAbsolutePath().normalize();
        if (!output.getFileName().toString().endsWith(".zip") || Files.exists(output, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Choose a new .rig.zip output file; existing files are retained");
        Path model = source.resolve("model.glb"), report = source.resolve("rigworks-unity-source.json");
        if (!Files.isRegularFile(model, LinkOption.NOFOLLOW_LINKS) || Files.size(model) > MAX_MODEL_BYTES)
            throw new IOException("Worker model is missing or exceeds 1 GiB: " + model);
        JsonObject metadata = readReport(report);
        buildPrepared(source, output, (scene, resource, hash) -> {
            var result = UnityWorkerAvatarAuthor.author(scene, metadata, resource, hash);
            return new UnityAvatarAuthor.Result(result.visual(), result.provenance());
        }, new cn.minerealms.rigworks.character.importing.AvatarImportControl());
    }

    @FunctionalInterface public interface Author {
        UnityAvatarAuthor.Result author(cn.minerealms.assimploader.model.AssimpScene scene,
                                        String modelResource, String modelHash) throws IOException;
    }

    /** Packages a converter-owned payload using the same round-trip validation as the Editor worker. */
    public static void buildPrepared(Path source, Path output, Author author,
                                      cn.minerealms.rigworks.character.importing.AvatarImportControl control) throws IOException {
        source = source.toAbsolutePath().normalize(); output = output.toAbsolutePath().normalize();
        if (output.startsWith(source)) throw new IOException("Avatar output must be outside its source payload directory");
        if (!output.getFileName().toString().endsWith(".zip") || Files.exists(output, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Choose a new .rig.zip output file; existing files are retained");
        Path model = source.resolve("model.glb");
        if (!Files.isRegularFile(model, LinkOption.NOFOLLOW_LINKS) || Files.size(model) > MAX_MODEL_BYTES)
            throw new IOException("Converted model is missing or exceeds 1 GiB: " + model);
        String modelHash = hash(model);
        Files.createDirectories(output.getParent());
        Path workspace = Files.createTempDirectory(output.getParent(), ".unity-avatar-");
        WorkbenchProjectStore.Project project = null, roundTrip = null;
        var store = new WorkbenchProjectStore(workspace.resolve("projects"));
        var verifier = new WorkbenchProjectStore(workspace.resolve("verify"));
        Path candidate = workspace.resolve("avatar.rig.zip");
        try {
            // A private seed prevents unrelated adjacent JSON, SDK paths and inspection logs entering the package.
            Path seed = Files.createDirectory(workspace.resolve("source"));
            copyPayload(source, seed, control);
            if (!hash(seed.resolve("model.glb")).equals(modelHash)) throw new IOException("Converted model changed while copying");
            control.checkCancelled();
            project = store.importAsset(seed.resolve("model.glb"));
            String modelResource = "rigworks:models/imported/unity/" + modelHash.substring(0, 24) + "/model.glb";
            var authored = author.author(project.scene(), modelResource, modelHash);
            var visual = authored.visual();
            UUID instance = UUID.randomUUID();
            String profileId = "rigworks:avatars/" + instance + "/profile.json";
            var extension = new JsonObject();
            extension.addProperty("version", 1);
            extension.addProperty("instanceId", instance.toString());
            extension.addProperty("profileId", profileId);
            extension.add("visual", CharacterVisualConfig.parseBounded(visual.json()));
            extension.add("unitySource", authored.provenance());
            var document = project.document().withExtension("rigworks", extension);
            String base = "extensions/rigworks/unity/";
            var sidecars = new LinkedHashMap<String, byte[]>();
            sidecars.put(base + "profile.json", bytes(visual.profile().toJson().toString()));
            sidecars.put(base + "equipment.json", bytes(visual.equipment().toJson().toString()));
            if (visual.rig() != null) sidecars.put(base + "rig.json", bytes(visual.rig()));
            if (visual.physics() != null) sidecars.put(base + "physics.json", bytes(visual.physics()));
            sidecars.put(base + "conversion.json", bytes(authored.provenance().toString()));
            store.exportZip(project, document, candidate, sidecars);
            int meshCount = project.scene().getMeshes().size();
            int clipCount = project.scene().getAnimations().size();
            store.discardImported(project);
            project = null;
            control.checkCancelled();
            roundTrip = verifier.importZip(candidate);
            Path restored = WorkbenchProjectStore.resolvePortable(roundTrip.directory(), roundTrip.document().sourcePath());
            if (!modelHash.equals(hash(restored))) throw new IOException("Round-trip model SHA-256 differs");
            var restoredExtension = roundTrip.document().extensions().getAsJsonObject("rigworks");
            var restoredVisual = CharacterVisualConfig.parse(restoredExtension.get("visual").toString());
            if (!restoredVisual.digest().equals(visual.digest())) throw new IOException("Round-trip character configuration differs");
            for (var bone : restoredVisual.profile().humanoid().values())
                if (roundTrip.scene().findNodeByName(bone.node()) == null)
                    throw new IOException("Round-trip humanoid node is missing: " + bone.node());
            if (roundTrip.scene().getMeshes().size() != meshCount
                    || roundTrip.scene().getAnimations().size() != clipCount)
                throw new IOException("Round-trip scene inventory differs");
            control.checkCancelled(); Files.move(candidate, output);
        } finally {
            if (roundTrip != null) verifier.discardImported(roundTrip);
            if (project != null) store.discardImported(project);
            Files.deleteIfExists(candidate);
            removeOwnedTree(workspace.resolve("source"));
            Files.deleteIfExists(workspace.resolve("projects"));
            Files.deleteIfExists(workspace.resolve("verify"));
            Files.deleteIfExists(workspace);
        }
    }

    private static void copyPayload(Path source, Path target,
                                     cn.minerealms.rigworks.character.importing.AvatarImportControl control) throws IOException {
        final long[] bytes = {0};
        Files.walkFileTree(source, new java.nio.file.SimpleFileVisitor<>() {
            @Override public java.nio.file.FileVisitResult preVisitDirectory(Path directory, java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                control.checkCancelled();
                if (source.relativize(directory).getNameCount() > 16) throw new IOException("Converted payload directory depth exceeds 16");
                if (!directory.equals(source)) Files.createDirectory(target.resolve(source.relativize(directory)));
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                control.checkCancelled();
                if (!attributes.isRegularFile() || Files.isSymbolicLink(file)) throw new IOException("Converted payload contains a non-regular file");
                String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                if (!file.equals(source.resolve("model.glb")) && !name.endsWith(".png") && !name.endsWith(".jpg")
                        && !name.endsWith(".jpeg") && !name.endsWith(".webp")) return java.nio.file.FileVisitResult.CONTINUE;
                bytes[0] = Math.addExact(bytes[0], attributes.size());
                if (bytes[0] > MAX_MODEL_BYTES) throw new IOException("Converted scene payload exceeds 1 GiB");
                try (var input = Files.newInputStream(file); var output = Files.newOutputStream(target.resolve(source.relativize(file)), java.nio.file.StandardOpenOption.CREATE_NEW)) {
                    byte[] buffer = new byte[65536];
                    for (int count; (count = input.read(buffer)) != -1;) { control.checkCancelled(); output.write(buffer, 0, count); }
                }
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    static void removeOwnedTree(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<>() {
            @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                Files.delete(file); return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(directory); return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    private static JsonObject readReport(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_REPORT_BYTES)
            throw new IOException("Worker report is missing or exceeds 8 MiB: " + file);
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = input.readNBytes(MAX_REPORT_BYTES + 1);
            if (bytes.length > MAX_REPORT_BYTES) throw new IOException("Worker report exceeds 8 MiB");
            String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            try (var reader = new JsonReader(new StringReader(text))) {
                reader.setLenient(false);
                validateJson(reader, 0, new int[1]);
                if (reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("Trailing Unity report data");
            }
            return JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid Unity worker report: " + file, invalid);
        }
    }

    private static void validateJson(JsonReader reader, int depth, int[] nodes) throws IOException {
        if (depth > 64 || ++nodes[0] > 500_000) throw new IOException("Unity report JSON exceeds depth/node limits");
        switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                reader.beginObject();
                var keys = new HashSet<String>();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    if (key.length() > 4096 || !keys.add(key)) throw new IOException("Duplicate or oversized Unity report key");
                    validateJson(reader, depth + 1, nodes);
                }
                reader.endObject();
            }
            case BEGIN_ARRAY -> {
                reader.beginArray();
                while (reader.hasNext()) validateJson(reader, depth + 1, nodes);
                reader.endArray();
            }
            case STRING, NUMBER -> reader.nextString();
            case BOOLEAN -> reader.nextBoolean();
            case NULL -> reader.nextNull();
            default -> throw new IOException("Unexpected Unity report JSON token");
        }
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static String hash(Path file) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(file)) {
                byte[] buffer = new byte[65536];
                for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
