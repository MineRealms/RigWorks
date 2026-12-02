package cn.minerealms.rigworks.unity.graph;

import cn.minerealms.assimploader.workbench.io.WorkbenchProjectStore;
import cn.minerealms.rigworks.character.core.CharacterVisualConfig;
import cn.minerealms.rigworks.character.importing.AvatarImportControl;
import cn.minerealms.rigworks.unity.archive.UnityPackageEntry;
import cn.minerealms.rigworks.unity.importing.UnityConversionCache;
import cn.minerealms.rigworks.unity.importing.UnityImportOptions;
import cn.minerealms.rigworks.unity.importing.UnityImportService;
import cn.minerealms.rigworks.internal.apache.commons.compress.archivers.tar.TarArchiveEntry;
import cn.minerealms.rigworks.internal.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Optional source-data oracle. Reads a project tree; never invokes or edits Unity Editor. */
class UnitySourceConversionOracleTest {
    @TempDir Path temporary;

    @Test void actualSourcePackageConvertsAndReusesDiskCacheWithoutEditor() throws Exception {
        String configured = System.getenv("RIGWORKS_UNITY_SOURCE_PROJECT");
        assumeTrue(configured != null, "Set RIGWORKS_UNITY_SOURCE_PROJECT to a read-only source project");
        Path project = Path.of(configured).toAbsolutePath();
        String prefab = System.getenv().getOrDefault("RIGWORKS_UNITY_SOURCE_PREFAB", "Assets/VoidLily/Prefab/VoidLily_V3.prefab");
        var limits = new UnityAssetGraph.Limits(16 * 1024 * 1024, 256L * 1024 * 1024, 100_000, 64, 8_000_000, 500_000, 10_000);
        var entries = new LinkedHashMap<String, UnityPackageEntry>();
        var budget = new UnityYamlReader.Budget(limits, () -> false);
        Set<String> extensions = Set.of("prefab", "fbx", "mat", "png", "jpg", "jpeg", "tga", "psd", "shader");
        try (var files = Files.walk(project.resolve("Assets"))) {
            for (Path meta : files.filter(file -> file.toString().endsWith(".meta")).toList()) {
                Path asset = Path.of(meta.toString().substring(0, meta.toString().length() - 5));
                if (!Files.isRegularFile(asset)) continue;
                String name = asset.getFileName().toString().toLowerCase(Locale.ROOT);
                String path = project.relativize(asset).toString().replace('\\', '/');
                if (!path.startsWith("Assets/VoidLily/") && !path.startsWith("Assets/Suzuryg/FaceEmo/Prefabs/")
                        && !name.endsWith(".shader")) continue;
                int dot = name.lastIndexOf('.');
                if (dot < 0 || !extensions.contains(name.substring(dot + 1))) continue;
                var metadata = UnityYamlReader.metadata(meta.toString(), UnityYamlReader.read(meta, budget), budget);
                String guid = (String) metadata.get("guid");
                if (guid == null || !guid.matches("[a-fA-F0-9]{32}")) throw new IllegalArgumentException("Missing source GUID: " + meta);
                entries.put(guid.toLowerCase(Locale.ROOT), new UnityPackageEntry(guid, guid, path, asset, meta, Files.size(asset), "", false));
            }
        }
        Path sourcePackage = temporary.resolve("VoidLily.unitypackage");
        try (var tar = new TarArchiveOutputStream(new GZIPOutputStream(Files.newOutputStream(sourcePackage)))) {
            for (var entry : entries.values()) {
                archiveFile(tar, entry.guid() + "/asset", entry.asset());
                archiveFile(tar, entry.guid() + "/asset.meta", entry.meta());
                byte[] pathname = entry.assetPath().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                var member = new TarArchiveEntry(entry.guid() + "/pathname"); member.setSize(pathname.length);
                tar.putArchiveEntry(member); tar.write(pathname); tar.closeArchiveEntry();
            }
        }
        String archiveOutput = System.getenv("RIGWORKS_UNITY_PACKAGE_OUTPUT");
        if (archiveOutput != null) {
            Path target = Path.of(archiveOutput).toAbsolutePath(); Files.createDirectories(target.getParent()); Files.copy(sourcePackage, target);
        }
        var options = new UnityImportOptions(UnityImportOptions.defaults().archive(), limits);
        try (var inspection = UnityImportService.inspect(sourcePackage, temporary.resolve("staging"), options, new AvatarImportControl())) {
            var graph = inspection.graph();
            var selected = graph.candidates().stream().filter(candidate -> candidate.assetPath().equals(prefab)).findFirst().orElseThrow();
            var cache = temporary.resolve("cache");
            var strict = assertThrows(java.io.IOException.class,
                    () -> UnityConversionCache.prepare(graph, selected, cache, 1.85, new AvatarImportControl()));
            assertTrue(strict.getMessage().contains("Missing Prefab/model source"), strict.getMessage());
            var first = UnityConversionCache.prepare(graph, selected, cache, 1.85, true, new AvatarImportControl());
            assertFalse(first.reused()); assertTrue(Files.size(first.archive()) > 1000);
            var second = UnityConversionCache.prepare(graph, selected, cache, 1.85, true, new AvatarImportControl());
            assertTrue(second.reused()); assertEquals(first.archive(), second.archive());
            var store = new WorkbenchProjectStore(temporary.resolve("verify"));
            var restored = store.importZip(first.archive());
            try {
                var extension = restored.document().extensions().getAsJsonObject("rigworks");
                var visual = CharacterVisualConfig.parse(extension.get("visual").toString());
                assertEquals(21, visual.profile().humanoid().size());
                assertEquals(1.85, restored.metadata().bounds().maxY() - restored.metadata().bounds().minY(), .01);
                assertTrue(restored.scene().getMeshes().stream().anyMatch(mesh -> !mesh.getBoneOffsets().isEmpty()));
                assertFalse(extension.getAsJsonObject("unitySource").get("requiresUnityEditor").getAsBoolean());
                String output = System.getenv("RIGWORKS_UNITY_SOURCE_OUTPUT");
                if (output != null) {
                    Path target = Path.of(output).toAbsolutePath(); Files.createDirectories(target.getParent()); Files.copy(first.archive(), target);
                    System.out.println("Source-converted RigWorks package: " + target);
                }
                System.out.println("Source conversion: nodes=" + restored.metadata().nodes().size() + " meshes=" + restored.scene().getMeshes().size()
                        + " materials=" + restored.scene().getMaterials().size() + " warnings=" + first.warnings().size());
            } finally { store.discardImported(restored); }
        }
    }

    private static void archiveFile(TarArchiveOutputStream tar, String name, Path source) throws Exception {
        var member = new TarArchiveEntry(name); member.setSize(Files.size(source));
        tar.putArchiveEntry(member); Files.copy(source, tar); tar.closeArchiveEntry();
    }
}
