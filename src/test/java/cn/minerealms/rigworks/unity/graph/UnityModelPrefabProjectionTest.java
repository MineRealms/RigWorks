package cn.minerealms.rigworks.unity.graph;

import cn.minerealms.rigworks.unity.archive.UnityPackageEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class UnityModelPrefabProjectionTest {
    private static final String PREFAB = "aa".repeat(16), MODEL = "bb".repeat(16);
    @TempDir Path directory;

    @Test void explicitProjectionRetainsSourceOverridesAndRewritesExactStrippedAliases() throws Exception {
        var graph = graph(false);
        var result = UnityModelPrefabProjection.project(graph, graph.candidates().get(0));
        var source = result.graph().entries().get(PREFAB);
        assertEquals(1, source.objects().size());
        var instance = source.objects().get(1L);
        var modifications = (Map<?, ?>) instance.fields().get("m_Modification");
        assertEquals(java.util.List.of(), modifications.get("m_AddedComponents"));
        var list = (java.util.List<?>) modifications.get("m_Modifications");
        var override = (Map<?, ?>) list.get(0);
        var ref = (Map<?, ?>) override.get("objectReference");
        assertEquals(MODEL, ref.get("guid")); assertEquals("400", ref.get("fileID"));
        assertEquals(0, result.candidate().rootFileId()); assertEquals(2, result.warnings().size());
        assertTrue(graph.entries().get(PREFAB).objects().containsKey(99L), "Original graph is retained");
    }

    @Test void ambiguousModelInstancesAreNotGuessed() throws Exception {
        var graph = graph(true);
        var failure = assertThrows(java.io.IOException.class, () -> UnityModelPrefabProjection.project(graph, graph.candidates().get(0)));
        assertTrue(failure.getMessage().contains("exactly one"));
    }

    private UnityAssetGraph graph(boolean duplicate) throws Exception {
        Path model = directory.resolve("body.fbx"), meta = directory.resolve("body.fbx.meta"), prefab = directory.resolve("avatar.prefab");
        Files.writeString(model, "source model placeholder; never loaded by projection");
        Files.writeString(meta, "fileFormatVersion: 2\nguid: " + MODEL + "\nModelImporter:\n  humanDescription:\n    human:\n    - humanName: Hips\n      boneName: hips\n");
        String instance = """
                --- !u!1001 &%d
                PrefabInstance:
                  m_SourcePrefab: {fileID: 100100000, guid: %s, type: 3}
                  m_Modification:
                    m_TransformParent: {fileID: 99}
                    m_Modifications:
                    - target: {fileID: 13700, guid: %s, type: 3}
                      propertyPath: m_ProbeAnchor
                      value: ''
                      objectReference: {fileID: 99}
                    m_AddedComponents: [{targetCorrespondingSourceObject: {fileID: 1}, addedObject: {fileID: 114}}]
                    m_AddedGameObjects: []
                """;
        Files.writeString(prefab, "%YAML 1.1\n%TAG !u! tag:unity3d.com,2011:\n" + instance.formatted(1, MODEL, MODEL)
                + (duplicate ? instance.formatted(2, MODEL, MODEL) : "")
                + "--- !u!4 &99 stripped\nTransform:\n  m_CorrespondingSourceObject: {fileID: 400, guid: " + MODEL + ", type: 3}\n  m_PrefabInstance: {fileID: 1}\n");
        return UnityAssetGraph.analyze(Map.of(PREFAB, new UnityPackageEntry(PREFAB, PREFAB, "Assets/avatar.prefab", prefab, null, Files.size(prefab), "", false),
                MODEL, new UnityPackageEntry(MODEL, MODEL, "Assets/body.fbx", model, meta, Files.size(model), "", false)), UnityAssetGraph.Limits.defaults(), () -> false);
    }
}
