package cn.minerealms.rigworks.unity.graph;

import cn.minerealms.rigworks.unity.archive.UnityPackageEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class UnityPrefabResolverTest {
    private static final String A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String C = "cccccccccccccccccccccccccccccccc";
    @TempDir Path directory;

    @Test void selectsOnlyRequestedSubtreeAndKeepsReferencesTypedAndImmutable() throws Exception {
        var graph = graph(entry(A, "Assets/Plain.prefab", basic(1, 4, 0, "Root") + basic(2, 5, 4, "Child")
                + basic(3, 6, 0, "Other") + component(137, 20, 2, "  m_Mesh: {fileID: 4300000, guid: " + B + "}\n")));
        var result = resolve(graph, A, 2);
        assertEquals(3, result.objects().size());
        assertEquals("Child", result.object(result.root()).fields().get("m_Name"));
        var child = result.object(result.localObjects().get(5L));
        assertTrue(reference(child.fields().get("m_Father")).isNull());
        var renderer = result.object(result.localObjects().get(20L));
        assertEquals(result.root(), reference(renderer.fields().get("m_GameObject")).target());
        assertTrue(reference(renderer.fields().get("m_Mesh")).isExternal());
        assertEquals(B, reference(renderer.fields().get("m_Mesh")).guid());
        assertThrows(UnsupportedOperationException.class, () -> result.objects().clear());
        assertThrows(UnsupportedOperationException.class, () -> child.fields().put("x", 3));
    }

    @Test void repeatedImportedInstancesHaveIndependentOverridesAndOneProviderLoad() throws Exception {
        var graph = graph(entry(A, "Assets/Two.prefab", basic(1, 4, 0, "Root")
                + instance(100, B, 4, modification(B, 1, "m_Name", "First", "{fileID: 0}"))
                + instance(200, B, 4, modification(B, 1, "m_Name", "Second", "{fileID: 0}"))), entry(B, "Assets/Body.fbx", "FBX"));
        var calls = new AtomicInteger();
        var source = imported();
        var result = UnityPrefabResolver.resolve(graph, A, 1, (asset, cancelled) -> { calls.incrementAndGet(); return source; }, () -> false);
        assertEquals(1, calls.get());
        var names = result.objects().values().stream().filter(o -> o.classId() == 1).map(o -> o.fields().get("m_Name")).toList();
        assertEquals(List.of("Root", "First", "Second"), names);
        assertEquals("Imported", source.get(1L).fields().get("m_Name"));
        assertEquals(2, result.objects().values().stream().filter(o -> o.source().guid().equals(B) && o.classId() == 1)
                .map(o -> o.id().instancePath()).distinct().count());
    }

    @Test void strippedAliasesAndOverridesUseTheOwningInstancesReferenceScope() throws Exception {
        String outer = instance(100, B, 0, modification(B, 20, "m_ProbeAnchor", "", "{fileID: 404}"))
                + stripped(1, 101, B, 1, 100) + stripped(4, 404, B, 4, 100);
        var graph = graph(entry(A, "Assets/A.prefab", outer), entry(B, "Assets/B.prefab", basic(1, 4, 0, "Base")
                + component(137, 20, 1, "  m_ProbeAnchor: {fileID: 0}\n")));
        var result = resolve(graph, A, 101);
        assertEquals(result.localObjects().get(101L), result.root());
        var renderer = result.objects().values().stream().filter(o -> o.classId() == 137).findFirst().orElseThrow();
        assertEquals(result.localObjects().get(404L), reference(renderer.fields().get("m_ProbeAnchor")).target());
    }

    @Test void nestedVariantOverridesAreAppliedBeforeTheOuterVariant() throws Exception {
        var graph = graph(entry(A, "Assets/A.prefab", instance(100, B, 0, modification(B, 11, "m_Name", "Outer", "{fileID: 0}"))
                        + stripped(1, 1, B, 11, 100)),
                entry(B, "Assets/B.prefab", instance(200, C, 0, modification(C, 1, "m_Name", "Middle", "{fileID: 0}"))
                        + stripped(1, 11, C, 1, 200)),
                entry(C, "Assets/C.prefab", basic(1, 4, 0, "Base")));
        var result = resolve(graph, A, 1);
        assertEquals("Outer", result.object(result.root()).fields().get("m_Name"));
        assertEquals(C, result.root().guid());
        assertEquals("root/100/200", result.root().instancePath());
    }

    @Test void arrayOverridesResizeAndResolveNullAndExternalReferences() throws Exception {
        String changes = modification(B, 20, "m_Materials.Array.size", "3", "{fileID: 0}")
                + modification(B, 20, "m_Materials.Array.data[1]", "", "{fileID: 2100000, guid: " + C + ", type: 2}")
                + modification(B, 20, "m_Materials.Array.data[0]", "", "{fileID: 0}")
                + modification(B, 20, "m_BlendShapeWeights.Array.size", "2", "{fileID: 0}")
                + modification(B, 20, "m_BlendShapeWeights.Array.data[1]", "65.5", "{fileID: 0}");
        var graph = graph(entry(A, "Assets/A.prefab", instance(100, B, 0, changes)),
                entry(B, "Assets/B.prefab", basic(1, 4, 0, "Base") + component(137, 20, 1,
                        "  m_Materials: [{fileID: 2100000, guid: " + C + ", type: 2}]\n  m_BlendShapeWeights: []\n")));
        var result = resolve(graph, A, 100);
        var renderer = result.objects().values().stream().filter(o -> o.classId() == 137).findFirst().orElseThrow();
        var materials = (List<?>) renderer.fields().get("m_Materials");
        assertEquals(3, materials.size());
        assertTrue(reference(materials.get(0)).isNull());
        assertEquals(C, reference(materials.get(1)).guid());
        assertEquals("65.5", ((List<?>) renderer.fields().get("m_BlendShapeWeights")).get(1));
        assertThrows(UnsupportedOperationException.class, () -> materials.clear());
    }

    @Test void addedObjectsComponentsAndRemovalRebuildTheEffectiveHierarchy() throws Exception {
        String instance = """
                --- !u!1001 &100
                PrefabInstance:
                  m_SourcePrefab: {fileID: 100100000, guid: %s}
                  m_Modification:
                    m_TransformParent: {fileID: 0}
                    m_Modifications: []
                    m_RemovedGameObjects: [{fileID: 2, guid: %s}]
                    m_RemovedComponents: [{fileID: 20, guid: %s}]
                    m_AddedGameObjects:
                    - targetCorrespondingSourceObject: {fileID: 4, guid: %s}
                      insertIndex: 0
                      addedObject: {fileID: 45}
                    m_AddedComponents:
                    - targetCorrespondingSourceObject: {fileID: 1, guid: %s}
                      insertIndex: -1
                      addedObject: {fileID: 114}
                """.formatted(B, B, B, B, B);
        var graph = graph(entry(A, "Assets/A.prefab", instance + basic(40, 45, 0, "Added") + component(114, 114, 40, "  setting: retained\n")),
                entry(B, "Assets/B.prefab", basic(1, 4, 0, "Base") + basic(2, 5, 4, "Removed")
                        + basic(3, 6, 5, "Removed grandchild") + component(137, 20, 1, "") + component(137, 21, 2, "")));
        var result = resolve(graph, A, 100);
        assertEquals(List.of("Added", "Base"), result.objects().values().stream().filter(o -> o.classId() == 1)
                .map(o -> o.fields().get("m_Name")).toList());
        assertFalse(result.objects().values().stream().anyMatch(o -> o.classId() == 137));
        var addedComponent = result.object(result.localObjects().get(114L));
        assertEquals(result.root(), reference(addedComponent.fields().get("m_GameObject")).target());
        var components = (List<?>) result.object(result.root()).fields().get("m_Component");
        assertEquals(2, components.size());
        assertTrue(components.stream().map(item -> reference(((Map<?, ?>) item).get("component")))
                .anyMatch(ref -> ref.target().equals(addedComponent.id())));
        var rootTransform = result.objects().values().stream().filter(o -> o.classId() == 4 && o.source().fileId() == 4).findFirst().orElseThrow();
        var children = (List<?>) rootTransform.fields().get("m_Children");
        assertEquals(1, children.size());
        assertEquals(result.localObjects().get(45L), reference(children.get(0)).target());
    }

    @Test void preservesEmptyStringsAsScalarOverrides() throws Exception {
        var graph = graph(entry(A, "Assets/A.prefab", instance(100, B, 0, modification(B, 1, "m_Name", "''", "{fileID: 0}"))),
                entry(B, "Assets/B.prefab", basic(1, 4, 0, "Base")));
        assertEquals("", resolve(graph, A, 100).object(resolve(graph, A, 100).root()).fields().get("m_Name"));
    }

    @Test void sourceAndTransformCyclesAndUnresolvedOverrideTargetsFailWithContext() throws Exception {
        var cyclic = graph(entry(A, "Assets/A.prefab", instance(100, B, 0, "")), entry(B, "Assets/B.prefab", instance(200, A, 0, "")));
        assertTrue(assertThrows(IOException.class, () -> resolve(cyclic, A, 100)).getMessage().contains("Cyclic Prefab"));
        var tree = graph(entry(A, "Assets/Cycle.prefab", basic(1, 4, 5, "One") + basic(2, 5, 4, "Two")));
        assertTrue(assertThrows(IOException.class, () -> resolve(tree, A, 1)).getMessage().contains("Cyclic Transform"));
        var bad = graph(entry(A, "Assets/A.prefab", instance(100, B, 0, modification(B, 999, "m_Name", "Unknown", "{fileID: 0}"))),
                entry(B, "Assets/B.prefab", basic(1, 4, 0, "Base")));
        String message = assertThrows(IOException.class, () -> resolve(bad, A, 100)).getMessage();
        assertTrue(message.contains("999")); assertTrue(message.contains("Unresolved source object"));
    }

    @Test void cancellationAndExpansionBudgetsAreEnforced() throws Exception {
        var graph = graph(entry(A, "Assets/A.prefab", basic(1, 4, 0, "Root")));
        assertThrows(InterruptedIOException.class, () -> UnityPrefabResolver.resolve(graph, A, 1, noModels(), () -> true));
        var objectLimits = new UnityPrefabResolver.Limits(16, 1, 1, 10, 100, 10);
        assertTrue(assertThrows(IOException.class, () -> UnityPrefabResolver.resolve(graph, A, 1, noModels(), objectLimits, () -> false))
                .getMessage().contains("object limit"));
        var oversized = graph(entry(A, "Assets/A.prefab", instance(100, B, 0, modification(B, 20, "m_Materials.Array.size", "11", "{fileID: 0}"))),
                entry(B, "Assets/B.prefab", basic(1, 4, 0, "Root") + component(137, 20, 1, "  m_Materials: []\n")));
        var arrayLimits = new UnityPrefabResolver.Limits(16, 3, 20, 10, 1000, 10);
        assertTrue(assertThrows(IOException.class, () -> UnityPrefabResolver.resolve(oversized, A, 100, noModels(), arrayLimits, () -> false))
                .getMessage().contains("Array size"));
    }

    private UnityPrefabResolver.Result resolve(UnityAssetGraph graph, String guid, long id) throws IOException {
        return UnityPrefabResolver.resolve(graph, guid, id, noModels(), () -> false);
    }

    private UnityPrefabResolver.ImportedObjects noModels() {
        return (asset, cancelled) -> { throw new IOException("Unexpected model import " + asset.entry().assetPath()); };
    }

    private static UnityPrefabResolver.Reference reference(Object value) { return assertInstanceOf(UnityPrefabResolver.Reference.class, value); }

    private Map<Long, UnityAssetGraph.UnityObject> imported() throws IOException {
        return graph(entry(C, "Assets/Temporary.prefab", basic(1, 4, 0, "Imported"))).entries().get(C).objects();
    }

    private UnityPackageEntry entry(String guid, String path, String yaml) throws IOException {
        Path file = Files.writeString(directory.resolve(guid + ".asset"), yaml);
        return new UnityPackageEntry(guid, guid, path, file, null, Files.size(file), "test", false);
    }

    private UnityAssetGraph graph(UnityPackageEntry... entries) throws IOException {
        var assets = new LinkedHashMap<String, UnityPackageEntry>();
        for (var entry : entries) assets.put(entry.guid(), entry);
        return UnityAssetGraph.analyze(assets, UnityAssetGraph.Limits.defaults(), () -> false);
    }

    private static String basic(long game, long transform, long father, String name) {
        return """
                --- !u!1 &%d
                GameObject:
                  m_Name: %s
                  m_IsActive: 1
                  m_Component: [{component: {fileID: %d}}]
                --- !u!4 &%d
                Transform:
                  m_GameObject: {fileID: %d}
                  m_Father: {fileID: %d}
                  m_Children: []
                  m_LocalPosition: {x: 0, y: 0, z: 0}
                  m_LocalRotation: {x: 0, y: 0, z: 0, w: 1}
                  m_LocalScale: {x: 1, y: 1, z: 1}
                """.formatted(game, name, transform, transform, game, father);
    }

    private static String component(long kind, long id, long game, String rest) {
        return "--- !u!" + kind + " &" + id + "\nComponent:\n  m_GameObject: {fileID: " + game + "}\n" + rest;
    }

    private static String instance(long id, String source, long parent, String changes) {
        return """
                --- !u!1001 &%d
                PrefabInstance:
                  m_SourcePrefab: {fileID: 100100000, guid: %s}
                  m_Modification:
                    m_TransformParent: {fileID: %d}
                    m_Modifications:
                %s
                """.formatted(id, source, parent, changes.isEmpty() ? "      []" : changes);
    }

    private static String modification(String guid, long target, String path, String value, String reference) {
        return """
                    - target: {fileID: %d, guid: %s}
                      propertyPath: %s
                      value: %s
                      objectReference: %s
                """.formatted(target, guid, path, value, reference);
    }

    private static String stripped(long type, long local, String source, long original, long instance) {
        return """
                --- !u!%d &%d stripped
                Object:
                  m_CorrespondingSourceObject: {fileID: %d, guid: %s}
                  m_PrefabInstance: {fileID: %d}
                """.formatted(type, local, original, source, instance);
    }
}
