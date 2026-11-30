package cn.minerealms.rigworks.unity.graph;

import cn.minerealms.rigworks.unity.archive.UnityPackageEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class UnityAssetGraphTest {
    private static final String A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String C = "cccccccccccccccccccccccccccccccc";
    private static final String D = "dddddddddddddddddddddddddddddddd";
    private static final String E = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
    @TempDir Path directory;

    @Test void structuredDocumentsPreserveFieldsAndRankAvatarWithoutExecutingScripts() throws Exception {
        String prefab = root() + """
                --- !u!137 &137
                SkinnedMeshRenderer:
                  m_GameObject: {fileID: 1}
                  m_Mesh: {fileID: 4300000, guid: '%s', type: 3}
                  m_Materials:
                  - {fileID: 2100000, guid: "%s", type: 2}
                --- !u!95 &95
                Animator:
                  m_GameObject: {fileID: 1}
                  m_Controller: {fileID: 9100000, guid: %s, type: 2}
                --- !u!114 &114
                MonoBehaviour:
                  m_GameObject: {fileID: 1}
                  m_Script: {fileID: 11500000, guid: %s, type: 3}
                  customFields: {nested: [{value: "00123", enabled: true}], text: "{fileID: 9}"}
                """.formatted(B.toUpperCase(), C, D, E);
        var graph = analyze(
                entry(A, "Assets/Avatar.prefab", prefab),
                entry(B, "Assets/Body.fbx", "Kaydara FBX Binary"),
                entry(C, "Assets/Face.mat", """
                        --- !u!21 &2100000
                        Material:
                          m_Name: Face
                        """),
                entry(D, "Assets/FX.controller", """
                        --- !u!91 &9100000
                        AnimatorController:
                          m_Name: FX
                        """),
                entry(E, "Packages/com.vrchat.avatars/Runtime/VRC_AvatarDescriptor.cs", "class NotExecuted {}"));
        assertFalse(graph.hasErrors());
        assertEquals(5, graph.entries().size());
        assertEquals(5, graph.entries().get(A).objects().size());
        assertEquals("00123", nestedValue(graph.entries().get(A).objects().get(114L)));
        assertTrue(graph.references().stream().anyMatch(r -> r.target().guid().equals(B)
                && r.target().fileId() == 4300000 && r.resolution() == UnityAssetGraph.Resolution.DEFERRED_SUBASSET));
        assertTrue(graph.references().stream().anyMatch(r -> r.target().guid().equals(C)
                && r.resolution() == UnityAssetGraph.Resolution.EXTERNAL));
        var candidate = graph.candidates().get(0);
        assertEquals("Avatar", candidate.rootName());
        assertTrue(candidate.dependenciesComplete());
        assertTrue(candidate.needsUnityWorker());
        assertTrue(candidate.reasons().stream().anyMatch(r -> r.contains("Descriptor") && r.contains("heuristic")));
        assertTrue(candidate.score() >= 260);
        assertFalse(graph.summary().get("conversionComplete").getAsBoolean());
        assertFalse(graph.summary().toString().contains(directory.toString()));
        assertThrows(UnsupportedOperationException.class, () -> graph.entries().clear());
        assertThrows(UnsupportedOperationException.class, () -> graph.entries().get(A).objects().clear());
        assertThrows(UnsupportedOperationException.class, () -> graph.entries().get(A).objects().get(114L).fields().clear());
        assertThrows(UnsupportedOperationException.class, () -> customFields(graph.entries().get(A).objects().get(114L)).clear());
    }

    @Test void signedFileIdsAndStrippedObjectsRetainExact64BitIdentity() throws Exception {
        var graph = analyze(entry(A, "Assets/Avatar.prefab", """
                --- !u!1 &-9223372036854775808
                GameObject:
                  m_Name: Signed IDs
                --- !u!4 &9223372036854775807 stripped
                Transform:
                  m_GameObject: {fileID: -9223372036854775808}
                  m_Father: {fileID: 0}
                """));
        assertFalse(graph.hasErrors());
        assertTrue(graph.entries().get(A).objects().containsKey(Long.MIN_VALUE));
        assertTrue(graph.entries().get(A).objects().get(Long.MAX_VALUE).stripped());
        assertEquals(Long.MIN_VALUE, graph.candidates().get(0).rootFileId());
        assertTrue(graph.candidates().get(0).needsUnityWorker());
    }

    @Test void missingSdkStillProducesCandidateFromSerializedTypeHeuristic() throws Exception {
        var graph = analyze(entry(A, "Assets/Avatar.prefab", root() + """
                --- !u!114 &114
                MonoBehaviour:
                  m_GameObject: {fileID: 1}
                  m_Script: {fileID: 11500000, guid: %s, type: 3}
                  m_EditorClassIdentifier: "VRC.SDK3.Avatars::VRC.SDK3.Avatars.Components.VRCAvatarDescriptor"
                """.formatted(E)));
        assertTrue(graph.candidates().get(0).score() >= 200);
        assertFalse(graph.candidates().get(0).dependenciesComplete());
        assertTrue(graph.diagnostics().stream().anyMatch(d -> d.code().equals("MISSING_ASSET") && d.field().endsWith("m_Script")));
    }

    @Test void unresolvedAndUnknownMonoBehavioursKeepFieldsWithDiagnostics() throws Exception {
        var graph = analyze(entry(A, "Assets/Avatar.prefab", root() + """
                --- !u!114 &114
                MonoBehaviour:
                  m_GameObject: {fileID: 1}
                  m_Script: {fileID: 11500000, guid: %s, type: 3}
                  mysterySetting: 42
                --- !u!114 &115
                MonoBehaviour:
                  m_GameObject: {fileID: 1}
                  m_Script: {fileID: 11500000, guid: %s, type: 3}
                """.formatted(E, B)), entry(B, "Assets/Editor/UntrustedScript.cs", "throw new Exception();"));
        assertEquals("42", graph.entries().get(A).objects().get(114L).fields().get("mysterySetting"));
        assertTrue(graph.diagnostics().stream().anyMatch(d -> d.code().equals("UNKNOWN_SCRIPT") && d.fileId() == 114));
        assertTrue(graph.diagnostics().stream().anyMatch(d -> d.code().equals("SCRIPT_NOT_EVALUATED") && d.fileId() == 115));
    }

    @Test void localMissingObjectsAreReportedWhileFbxSubassetsAreDeferred() throws Exception {
        assertEquals(32, "0000000000000000f000000000000000".length());
        var graph = analyze(entry(A, "Assets/Avatar.prefab", root() + """
                --- !u!137 &137
                SkinnedMeshRenderer:
                  m_GameObject: {fileID: 1}
                  m_Bones: [{fileID: 999}]
                  m_Mesh: {fileID: 4300000, guid: %s, type: 3}
                  m_Shader: {fileID: 4800000, guid: 0000000000000000f000000000000000, type: 0}
                """.formatted(B)), entry(B, "Assets/Model.fbx", "FBX binary payload"));
        assertTrue(graph.references().stream().anyMatch(r -> r.target().fileId() == 999 && r.resolution() == UnityAssetGraph.Resolution.MISSING_OBJECT));
        assertTrue(graph.references().stream().anyMatch(r -> r.target().guid().equals(B) && r.resolution() == UnityAssetGraph.Resolution.DEFERRED_SUBASSET));
        assertTrue(graph.references().stream().anyMatch(r -> r.resolution() == UnityAssetGraph.Resolution.BUILTIN));
        assertFalse(graph.diagnostics().stream().anyMatch(d -> d.code().equals("MISSING_OBJECT") && d.message().contains(B)));
    }

    @Test void similarlySpelledGuidDoesNotBecomeABuiltin() throws Exception {
        var graph = analyze(entry(A, "Assets/Exact.prefab", root() + """
                --- !u!114 &114
                MonoBehaviour:
                  resource: {fileID: 1, guid: 0000000000000000f000000000000001}
                  malformed: {fileID: 1, guid: 0000000000000000f0000000000000000}
                """));
        assertTrue(graph.references().stream().anyMatch(r -> r.field().endsWith("resource") && r.resolution() == UnityAssetGraph.Resolution.MISSING_ASSET));
        assertTrue(graph.diagnostics().stream().anyMatch(d -> d.code().equals("INVALID_REFERENCE") && d.field().endsWith("malformed")));
    }

    @Test void duplicateObjectIdsAndYamlKeysCannotProduceAValidAsset() throws Exception {
        var duplicateIds = analyze(entry(A, "Assets/Avatar.prefab", root() + """
                --- !u!1 &1
                GameObject:
                  m_Name: Duplicate
                """));
        assertInvalid(duplicateIds);
        var duplicateKeys = analyze(entry(B, "Assets/Other.prefab", """
                --- !u!1 &1
                GameObject:
                  m_Name: First
                  m_Name: Second
                """));
        assertInvalid(duplicateKeys);
    }

    @Test void customTagsAliasesAndComplexKeysAreRejectedWithoutObjectConstruction() throws Exception {
        for (String value : List.of("payload: !!java/object:java.lang.ProcessBuilder {}", "payload: &anchor [1, 2]\n  copied: *anchor",
                "? [complex, key]\n  : value")) {
            var graph = analyze(entry(A, "Assets/Untrusted.prefab", "--- !u!114 &1\nMonoBehaviour:\n  " + value + "\n"));
            assertInvalid(graph);
        }
        assertFalse(Files.exists(directory.resolve("unexpected-output")));
    }

    @Test void malformedGuidAndOverflowingReferenceAreContextualErrors() throws Exception {
        var graph = analyze(entry(A, "Assets/Avatar.prefab", root() + """
                --- !u!114 &114
                MonoBehaviour:
                  badGuid: {fileID: 1, guid: "not-a-guid"}
                  badId: {fileID: 9223372036854775808}
                """));
        assertTrue(graph.hasErrors());
        assertEquals(2, graph.diagnostics().stream().filter(d -> d.code().equals("INVALID_REFERENCE")).count());
        assertFalse(graph.candidates().get(0).dependenciesComplete());
    }

    @Test void traversalAndMissingDependencyPropagationAreCycleSafe() throws Exception {
        var graph = analyze(entry(A, "Assets/A.prefab", root() + referenceDoc(B)),
                entry(B, "Assets/B.asset", referenceDoc(A) + """
                        --- !u!114 &2
                        MonoBehaviour:
                          missing: {fileID: 1, guid: %s}
                        """.formatted(C)));
        assertEquals(Set.of(A, B, C), graph.dependencies(A));
        assertEquals(Set.of(A, B, C), graph.dependencies(B));
        assertFalse(graph.candidates().get(0).dependenciesComplete());
    }

    @Test void nestedPrefabMarksActualRootAsRequiringUnityResolution() throws Exception {
        var graph = analyze(entry(A, "Assets/Variant.prefab", root() + """
                --- !u!1001 &1001
                PrefabInstance:
                  m_Modification:
                    m_TransformParent: {fileID: 4}
                  m_SourcePrefab: {fileID: 100100000, guid: %s, type: 3}
                """.formatted(B)));
        assertEquals(1, graph.candidates().get(0).rootFileId());
        assertTrue(graph.candidates().get(0).needsUnityWorker());
    }

    @Test void binarySerializedAssetsAreExplicitlyUnsupported() throws Exception {
        var graph = analyze(entry(A, "Assets/Binary.prefab", "\0\0\0\u0014binary"));
        assertEquals(UnityAssetGraph.Encoding.UNSUPPORTED_SERIALIZED, graph.entries().get(A).encoding());
        assertTrue(graph.diagnostics().stream().anyMatch(d -> d.code().equals("BINARY_REQUIRES_UNITY")));
        assertTrue(graph.candidates().get(0).needsUnityWorker());
        assertFalse(graph.candidates().get(0).dependenciesComplete());
        assertFalse(graph.summary().get("conversionComplete").getAsBoolean());
    }

    @Test void childComponentsBelongToTheirOwnSceneRoot() throws Exception {
        var graph = analyze(entry(A, "Assets/Scene.unity", root() + """
                --- !u!1 &2
                GameObject:
                  m_Name: Character
                --- !u!4 &20
                Transform:
                  m_GameObject: {fileID: 2}
                  m_Father: {fileID: 0}
                --- !u!1 &3
                GameObject:
                  m_Name: Body
                --- !u!4 &30
                Transform:
                  m_GameObject: {fileID: 3}
                  m_Father: {fileID: 20}
                --- !u!137 &137
                SkinnedMeshRenderer:
                  m_GameObject: {fileID: 3}
                """));
        assertEquals(1, graph.candidates().size());
        assertEquals(2, graph.candidates().get(0).rootFileId());
        assertEquals("Character", graph.candidates().get(0).rootName());
    }

    @Test void ordinarySceneNeedsUnityForPresentFbxSubassets() throws Exception {
        var graph = analyze(entry(A, "Assets/Character.unity", root() + """
                --- !u!137 &137
                SkinnedMeshRenderer:
                  m_GameObject: {fileID: 1}
                  m_Mesh: {fileID: 4300000, guid: %s, type: 3}
                """.formatted(B)), entry(B, "Assets/Body.fbx", "Kaydara FBX Binary"));
        var candidate = graph.candidates().get(0);
        assertTrue(candidate.dependenciesComplete(), "the source file exists in the archive");
        assertTrue(candidate.needsUnityWorker(), "the imported FBX object/fileID has not been decoded");
        assertTrue(candidate.reasons().stream().anyMatch(reason -> reason.contains("subasset")));
        assertTrue(graph.summary().getAsJsonArray("candidates").get(0).getAsJsonObject().get("needsUnityWorker").getAsBoolean());
    }

    @Test void unityResolutionPropagatesThroughMaterialDependenciesButNotUnrelatedAssets() throws Exception {
        var graph = analyze(entry(A, "Assets/Avatar.prefab", root() + """
                --- !u!137 &137
                SkinnedMeshRenderer:
                  m_GameObject: {fileID: 1}
                  m_Materials: [{fileID: 2100000, guid: %s, type: 2}]
                """.formatted(B)), entry(B, "Assets/Face.mat", """
                --- !u!21 &2100000
                Material:
                  m_Texture: {fileID: 2800000, guid: %s, type: 3}
                """.formatted(C)), entry(C, "Assets/Face.png", "texture bytes"),
                entry(D, "Assets/Other.prefab", root()), entry(E, "Assets/Unused.controller", "binary controller"));
        var avatar = graph.candidates().stream().filter(candidate -> candidate.guid().equals(A)).findFirst().orElseThrow();
        var other = graph.candidates().stream().filter(candidate -> candidate.guid().equals(D)).findFirst().orElseThrow();
        assertTrue(avatar.dependenciesComplete());
        assertTrue(avatar.needsUnityWorker());
        assertTrue(other.dependenciesComplete());
        assertFalse(other.needsUnityWorker(), "unreferenced imported resources cannot affect another avatar");
    }

    @Test void binaryDependenciesAndMissingObjectsCannotClaimCompleteStaticResolution() throws Exception {
        var graph = analyze(entry(A, "Assets/Avatar.prefab", root() + """
                --- !u!95 &95
                Animator:
                  m_GameObject: {fileID: 1}
                  m_Controller: {fileID: 9100000, guid: %s, type: 2}
                """.formatted(B)), entry(B, "Assets/Animation.controller", "binary controller"));
        assertTrue(graph.candidates().get(0).needsUnityWorker());
        var missing = analyze(entry(C, "Assets/Missing.prefab", root() + """
                --- !u!137 &137
                SkinnedMeshRenderer:
                  m_GameObject: {fileID: 1}
                  m_Bones: [{fileID: 999}]
                """));
        assertFalse(missing.candidates().get(0).dependenciesComplete());
        assertTrue(missing.candidates().get(0).needsUnityWorker());
    }

    @Test void deferredResolutionPropagatesThroughCyclesWithoutChangingSourceCompleteness() throws Exception {
        var graph = analyze(entry(A, "Assets/Avatar.prefab", root() + referenceDoc(B)),
                entry(B, "Assets/Configuration.asset", referenceDoc(A) + """
                        --- !u!114 &2
                        MonoBehaviour:
                          mesh: {fileID: 4300000, guid: %s, type: 3}
                        """.formatted(C)), entry(C, "Assets/Body.fbx", "FBX binary"));
        assertTrue(graph.candidates().get(0).dependenciesComplete());
        assertTrue(graph.candidates().get(0).needsUnityWorker());
    }

    @Test void aTextHeaderWithoutObjectsIsNotAValidPrefab() throws Exception {
        assertInvalid(analyze(entry(A, "Assets/Empty.prefab", "%YAML 1.1\n%TAG !u! tag:unity3d.com,2011:\n")));
    }

    @Test void nestingAndGlobalBudgetsAbortAnalysisBeforeRecursiveComposition() throws Exception {
        String deeplyNested = "--- !u!1 &1\nGameObject:\n  value: " + "[".repeat(20) + "0" + "]".repeat(20) + "\n";
        var limits = new UnityAssetGraph.Limits(4096, 8192, 10, 8, 1000, 100, 100);
        var entry = entry(A, "Assets/Deep.prefab", deeplyNested);
        assertThrows(IOException.class, () -> UnityAssetGraph.analyze(Map.of(A, entry), limits, () -> false));
        var tinyFile = new UnityAssetGraph.Limits(16, 32, 10, 8, 1000, 100, 100);
        assertThrows(IOException.class, () -> UnityAssetGraph.analyze(Map.of(A, entry), tinyFile, () -> false));
        var fewDocuments = new UnityAssetGraph.Limits(4096, 8192, 1, 8, 1000, 100, 100);
        var multi = entry(B, "Assets/Many.prefab", root());
        assertThrows(IOException.class, () -> UnityAssetGraph.analyze(Map.of(B, multi), fewDocuments, () -> false));
        var fewReferences = new UnityAssetGraph.Limits(4096, 8192, 100, 8, 1000, 1, 100);
        assertThrows(IOException.class, () -> UnityAssetGraph.analyze(Map.of(B, multi), fewReferences, () -> false));
        var longKey = entry(C, "Assets/LongKey.prefab", "--- !u!1 &1\nGameObject:\n  ? " + "x".repeat(1025) + "\n  : 0\n");
        assertThrows(IOException.class, () -> UnityAssetGraph.analyze(Map.of(C, longKey), limits, () -> false));
    }

    @Test void cancellationIsNotConvertedIntoAParseWarning() throws Exception {
        var entry = entry(A, "Assets/Avatar.prefab", root());
        assertThrows(InterruptedIOException.class,
                () -> UnityAssetGraph.analyze(Map.of(A, entry), UnityAssetGraph.Limits.defaults(), () -> true));
    }

    @Test void metadataUsesStructuredYamlAndRetainsQuotedNumericGuids() throws Exception {
        var asset = entry(A, "Assets/Avatar.prefab", root());
        Path meta = Files.writeString(directory.resolve("avatar.meta"), """
                fileFormatVersion: 2
                guid: '00000000000000000000000000000123'
                ModelImporter:
                  externalObjects:
                  - first: {type: UnityEngine.Material, assembly: UnityEngine.CoreModule}
                    second: {fileID: 2100000, guid: %s, type: 2}
                """.formatted(B));
        var withMeta = new UnityPackageEntry(asset.archiveKey(), asset.guid(), asset.assetPath(), asset.asset(), meta,
                asset.bytes(), asset.sha256(), false);
        var graph = analyze(withMeta);
        assertEquals("00000000000000000000000000000123", graph.entries().get(A).metadata().get("guid"));
        assertTrue(graph.references().stream().anyMatch(r -> r.source().fileId() == 0 && r.field().startsWith("$meta.ModelImporter")));
    }

    private static String root() {
        return """
                %YAML 1.1
                %TAG !u! tag:unity3d.com,2011:
                --- !u!1 &1
                GameObject:
                  m_Name: Avatar
                  m_Component:
                  - component: {fileID: 4}
                --- !u!4 &4
                Transform:
                  m_GameObject: {fileID: 1}
                  m_Father: {fileID: 0}
                  m_LocalPosition: {x: 0, y: 0, z: 0}
                """;
    }

    private static String referenceDoc(String target) {
        return "--- !u!114 &114\nMonoBehaviour:\n  dependency: {fileID: 114, guid: " + target + "}\n";
    }

    private UnityPackageEntry entry(String guid, String path, String content) throws IOException {
        Path file = Files.write(directory.resolve(guid + ".asset"), content.getBytes(StandardCharsets.UTF_8));
        return new UnityPackageEntry(guid, guid, path, file, null, Files.size(file), "test", false);
    }

    private UnityAssetGraph analyze(UnityPackageEntry... entries) throws IOException {
        var byGuid = new LinkedHashMap<String, UnityPackageEntry>();
        for (var entry : entries) byGuid.put(entry.guid(), entry);
        return UnityAssetGraph.analyze(byGuid, UnityAssetGraph.Limits.defaults(), () -> false);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> customFields(UnityAssetGraph.UnityObject object) {
        return (Map<String, Object>) object.fields().get("customFields");
    }

    private static Object nestedValue(UnityAssetGraph.UnityObject object) {
        var nested = (List<?>) customFields(object).get("nested");
        return ((Map<?, ?>) nested.get(0)).get("value");
    }

    private static void assertInvalid(UnityAssetGraph graph) {
        assertTrue(graph.hasErrors());
        assertTrue(graph.diagnostics().stream().anyMatch(d -> d.code().equals("INVALID_YAML")));
        assertEquals(UnityAssetGraph.Encoding.INVALID_YAML, graph.entries().values().iterator().next().encoding());
    }
}
