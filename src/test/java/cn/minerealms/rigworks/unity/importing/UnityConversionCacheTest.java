package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.character.importing.AvatarImportControl;
import cn.minerealms.rigworks.unity.archive.UnityPackageEntry;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class UnityConversionCacheTest {
    @TempDir Path directory;

    @Test void keyIncludesMetadataSelectionModeAndHeightAndHonorsCancellation() throws Exception {
        String guid = "ab".repeat(16);
        Path file = directory.resolve("body.fbx"), meta = directory.resolve("body.fbx.meta");
        Files.writeString(file, "binary payload"); Files.writeString(meta, "guid: " + guid + "\nModelImporter: {}\n");
        var entry = new UnityPackageEntry(guid, guid, "Assets/body.fbx", file, meta, Files.size(file), "", false);
        var graph = UnityAssetGraph.analyze(Map.of(guid, entry), UnityAssetGraph.Limits.defaults(), () -> false);
        var candidate = new UnityAssetGraph.AvatarCandidate(guid, "Assets/avatar.prefab", 1, "avatar", 1, java.util.List.of(), true, true);
        String key = UnityConversionCache.key(graph, candidate, 1.85, new AvatarImportControl());
        assertEquals(key, UnityConversionCache.key(graph, candidate, 1.85, new AvatarImportControl()));
        assertNotEquals(key, UnityConversionCache.key(graph, candidate, 1.8, new AvatarImportControl()));
        assertNotEquals(key, UnityConversionCache.key(graph, candidate, 1.85, true, new AvatarImportControl()));
        Files.writeString(meta, "guid: " + guid + "\nModelImporter: {globalScale: 1.1}\n");
        assertNotEquals(key, UnityConversionCache.key(graph, candidate, 1.85, new AvatarImportControl()));
        var cancelled = new AvatarImportControl(); cancelled.cancel();
        assertThrows(java.io.InterruptedIOException.class, () -> UnityConversionCache.key(graph, candidate, 1.85, cancelled));
    }
}
