package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.character.importing.AvatarImportControl;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** Content-addressed conversion cache. Source payloads are never required by the published avatar. */
public final class UnityConversionCache {
    public record Result(Path archive, boolean reused, String key, List<String> warnings) {
        public Result { warnings = List.copyOf(warnings); }
    }
    private UnityConversionCache() {}

    public static Result prepare(UnityAssetGraph graph, UnityAssetGraph.AvatarCandidate selected, Path cache,
                                  double height, AvatarImportControl control) throws IOException {
        return prepare(graph, selected, cache, height, false, control);
    }

    public static Result prepare(UnityAssetGraph graph, UnityAssetGraph.AvatarCandidate selected, Path cache,
                                  double height, boolean modelOnly, AvatarImportControl control) throws IOException {
        String key = key(graph, selected, height, modelOnly, control);
        Path root = cache.toAbsolutePath().normalize(), destination = root.resolve(key);
        Files.createDirectories(root);
        if (Files.isSymbolicLink(root)) throw new IOException("Unity cache root cannot be a symbolic link");
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) return read(destination, key, control);
        Path staging = Files.createTempDirectory(root, ".unity-conversion-");
        try {
            var converted = UnityAvatarConverter.convert(graph, selected, staging.resolve("avatar.rig.zip"), height, modelOnly, control);
            var manifest = new JsonObject(); manifest.addProperty("version", 1); manifest.addProperty("key", key);
            manifest.addProperty("archiveSha256", hash(converted.archive(), control));
            manifest.addProperty("modelSha256", converted.modelSha256());
            var warnings = new com.google.gson.JsonArray(); converted.warnings().forEach(warnings::add); manifest.add("warnings", warnings);
            Files.writeString(staging.resolve("conversion.json"), manifest.toString(), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE_NEW);
            control.checkCancelled();
            try { Files.move(staging, destination, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
            catch (java.nio.file.AtomicMoveNotSupportedException unsupported) { Files.move(staging, destination); }
            return new Result(destination.resolve("avatar.rig.zip"), false, key, converted.warnings());
        } finally { UnityWorkerPackageCli.removeOwnedTree(staging); }
    }

    static String key(UnityAssetGraph graph, UnityAssetGraph.AvatarCandidate candidate, double height,
                       AvatarImportControl control) throws IOException {
        return key(graph, candidate, height, false, control);
    }

    static String key(UnityAssetGraph graph, UnityAssetGraph.AvatarCandidate candidate, double height,
                       boolean modelOnly, AvatarImportControl control) throws IOException {
        if (!Double.isFinite(height) || height < .1 || height > 10) throw new IOException("Invalid avatar target height");
        var digest = digest();
        field(digest, UnityAvatarConverter.VERSION); field(digest, candidate.guid());
        field(digest, Long.toString(candidate.rootFileId())); field(digest, Double.toHexString(height));
        field(digest, Boolean.toString(modelOnly));
        for (var entry : graph.entries().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey()).toList()) {
            control.checkCancelled();
            var asset = entry.getValue().entry();
            field(digest, entry.getKey()); field(digest, asset.assetPath());
            field(digest, asset.sha256().isBlank() && asset.asset() != null ? hash(asset.asset(), control) : asset.sha256());
            field(digest, asset.meta() == null ? "" : hash(asset.meta(), control));
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Result read(Path directory, String key, AvatarImportControl control) throws IOException {
        Path archive = directory.resolve("avatar.rig.zip"), metadata = directory.resolve("conversion.json");
        if (Files.isSymbolicLink(directory) || !Files.isRegularFile(metadata, LinkOption.NOFOLLOW_LINKS)
                || Files.size(metadata) > 4 * 1024 * 1024 || !Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)
                || Files.size(archive) > 1024L * 1024 * 1024)
            throw new IOException("Incomplete Unity conversion cache; remove only this cache entry and retry: " + directory);
        try {
            var manifest = JsonParser.parseString(Files.readString(metadata, StandardCharsets.UTF_8)).getAsJsonObject();
            if (manifest.get("version").getAsInt() != 1 || !key.equals(manifest.get("key").getAsString())
                    || !hash(archive, control).equals(manifest.get("archiveSha256").getAsString()))
                throw new IOException("Unity conversion cache integrity check failed: " + directory);
            var warnings = new java.util.ArrayList<String>();
            for (var item : manifest.getAsJsonArray("warnings")) warnings.add(item.getAsString());
            control.checkCancelled();
            return new Result(archive, true, key, warnings);
        } catch (RuntimeException invalid) { throw new IOException("Invalid Unity conversion cache manifest: " + directory, invalid); }
    }

    private static void field(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array()); digest.update(bytes);
    }
    static String hash(Path file, AvatarImportControl control) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected regular source asset: " + file);
        var digest = digest();
        try (var input = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536];
            for (int count; (count = input.read(buffer)) != -1;) { control.checkCancelled(); digest.update(buffer, 0, count); }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
