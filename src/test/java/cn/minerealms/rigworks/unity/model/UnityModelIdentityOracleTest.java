package cn.minerealms.rigworks.unity.model;

import cn.minerealms.assimploader.core.AssimpModelLoader;
import cn.minerealms.assimploader.core.ModelImportMode;
import cn.minerealms.assimploader.model.AssimpNode;
import cn.minerealms.rigworks.unity.archive.UnityPackageEntry;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Opt-in comparisons against an externally exported Unity AssetDatabase identity oracle. */
class UnityModelIdentityOracleTest {
    @Test void compareEveryExportedSourceIdentity() throws Exception {
        String configured = System.getenv("RIGWORKS_UNITY_IDENTITY_ORACLE");
        assumeTrue(configured != null, "Set RIGWORKS_UNITY_IDENTITY_ORACLE to a read-only identity report");
        JsonObject oracle = JsonParser.parseString(Files.readString(Path.of(configured))).getAsJsonObject();
        int compared = 0;
        for (var value : oracle.getAsJsonArray("objects")) {
            var item = value.getAsJsonObject();
            int type = item.get("classId").getAsInt();
            long actual = item.get("fileId").getAsLong();
            String path = item.get("path").getAsString(), name = item.get("name").getAsString();
            Long expected = switch (type) {
                case 1 -> UnityModelIdentities.gameObject(path);
                case 4 -> UnityModelIdentities.transform(path);
                case 95 -> UnityModelIdentities.component(path, "Animator");
                case 137 -> UnityModelIdentities.component(path, "SkinnedMeshRenderer");
                case 23 -> UnityModelIdentities.component(path, "MeshRenderer");
                case 33 -> UnityModelIdentities.component(path, "MeshFilter");
                case 43 -> UnityModelIdentities.subAsset("Mesh", name);
                case 21 -> UnityModelIdentities.subAsset("Material", name);
                default -> null;
            };
            if (expected != null) { assertEquals(actual, expected.longValue(), type + " " + path); compared++; }
        }
        assertTrue(compared > 0);
        System.out.println("Unity ModelImporter source identities matched: " + compared);
    }

    @Test void inspectActualAssimpSourceHierarchy() throws Exception {
        String source = System.getenv("RIGWORKS_UNITY_IDENTITY_SOURCE");
        String configured = System.getenv("RIGWORKS_UNITY_IDENTITY_ORACLE");
        assumeTrue(source != null && configured != null, "Set identity source and oracle paths for native model comparison");
        var scene = new AssimpModelLoader().loadModel(Path.of(source), ModelImportMode.DYNAMIC);
        var result = new JsonObject(); var nodes = new JsonArray(); var meshes = new JsonArray(); var materials = new JsonArray();
        var hierarchy = new LinkedHashMap<String, AssimpNode>();
        visit(scene.getRootNode(), "", nodes, hierarchy);
        result.add("nodes", nodes);
        scene.getMeshes().forEach(mesh -> {
            var entry = new JsonObject(); entry.addProperty("index", mesh.getIndex()); entry.addProperty("name", mesh.getName());
            entry.addProperty("vertices", mesh.getVertexCount()); entry.addProperty("materialIndex", mesh.getMaterialIndex());
            var morphs = new JsonArray(); mesh.getMorphTargets().forEach(morph -> morphs.add(morph.getName()));
            entry.add("morphs", morphs); meshes.add(entry);
        });
        scene.getMaterials().forEach(material -> { var entry = new JsonObject(); entry.addProperty("index", material.getIndex());
            entry.addProperty("name", material.getName()); materials.add(entry); });
        result.add("meshes", meshes); result.add("materials", materials);
        Files.writeString(Path.of(configured).resolveSibling("assimp-source-index.json"), result.toString());
        var oracle = JsonParser.parseString(Files.readString(Path.of(configured))).getAsJsonObject();
        int matches = 0;
        for (var value : oracle.getAsJsonArray("objects")) {
            var object = value.getAsJsonObject();
            if (object.get("classId").getAsInt() != 4) continue;
            String path = object.get("path").getAsString();
            if (hierarchy.containsKey(path)) matches++;
        }
        System.out.println("Assimp paths matching Unity source hierarchy: " + matches + "; Assimp nodes=" + hierarchy.size());
        assertTrue(matches > 0);
    }

    @Test void sourceMorphOrderingMatchesUnityRatherThanAssimpIterationOrder() throws Exception {
        String source = System.getenv("RIGWORKS_UNITY_IDENTITY_SOURCE");
        String configured = System.getenv("RIGWORKS_UNITY_IDENTITY_ORACLE");
        assumeTrue(source != null && configured != null, "Set identity source and oracle paths for Morph order comparison");
        var metadata = FbxModelMetadata.read(Path.of(source), () -> false);
        var oracle = JsonParser.parseString(Files.readString(Path.of(configured))).getAsJsonObject();
        int matched = 0;
        for (var value : oracle.getAsJsonArray("objects")) {
            var item = value.getAsJsonObject();
            if (item.get("classId").getAsInt() != 137 || !item.has("morphNames") || item.get("morphNames").isJsonNull()) continue;
            var names = new java.util.ArrayList<String>(); item.getAsJsonArray("morphNames").forEach(name -> names.add(name.getAsString()));
            if (names.isEmpty()) continue;
            assertEquals(names, metadata.morphNames().get(item.get("path").getAsString()), item.get("path").getAsString());
            if (item.has("morphWeights")) {
                var weights = metadata.morphDefaults().get(item.get("path").getAsString());
                for (int index = 0; index < weights.size(); index++) assertEquals(item.getAsJsonArray("morphWeights").get(index).getAsDouble(), weights.get(index), 1e-5);
            }
            matched += names.size();
        }
        assertTrue(matched > 0);
        System.out.println("Unity source Morph indices matched: " + matched);
    }

    @Test void importedObjectProviderMatchesUnityTransformsMaterialsAndMorphSlots() throws Exception {
        String source = System.getenv("RIGWORKS_UNITY_IDENTITY_SOURCE"), configured = System.getenv("RIGWORKS_UNITY_IDENTITY_ORACLE");
        assumeTrue(source != null && configured != null, "Set identity source and oracle paths for imported-object comparison");
        var file = Path.of(source); var oracle = JsonParser.parseString(Files.readString(Path.of(configured))).getAsJsonObject();
        String guid = oracle.getAsJsonArray("objects").get(0).getAsJsonObject().get("guid").getAsString();
        var entry = new UnityPackageEntry(guid, guid, oracle.get("source").getAsString(), file, Path.of(source + ".meta"), Files.size(file), "", false);
        var graph = UnityAssetGraph.analyze(Map.of(guid, entry), UnityAssetGraph.Limits.defaults(), () -> false);
        var scene = new AssimpModelLoader().loadModel(file, ModelImportMode.DYNAMIC);
        var imported = UnityImportedModel.build(graph.entries().get(guid), scene, FbxModelMetadata.read(file, () -> false), () -> false);
        int compared = 0;
        for (var value : oracle.getAsJsonArray("objects")) {
            var object = value.getAsJsonObject(); int type = object.get("classId").getAsInt(); if (type == 0) continue;
            long id = object.get("fileId").getAsLong(); var actual = imported.objects().get(id);
            assertNotNull(actual, type + " " + object.get("path")); assertEquals(type, actual.classId()); compared++;
            if (type == 4) {
                assertVector(object.getAsJsonArray("localPosition"), (Map<?, ?>) actual.fields().get("m_LocalPosition"), false, object.get("path") + " position");
                assertVector(object.getAsJsonArray("localRotation"), (Map<?, ?>) actual.fields().get("m_LocalRotation"), true, object.get("path") + " rotation");
                assertVector(object.getAsJsonArray("localScale"), (Map<?, ?>) actual.fields().get("m_LocalScale"), false, object.get("path") + " scale");
            } else if (type == 137) {
                var slots = (java.util.List<?>) actual.fields().get("m_Materials");
                var expected = object.getAsJsonArray("materialNames"); assertEquals(expected.size(), slots.size());
                for (int index = 0; index < slots.size(); index++) assertEquals(UnityModelIdentities.subAsset("Material", expected.get(index).getAsString()),
                        ((Number) ((Map<?, ?>) slots.get(index)).get("fileID")).longValue());
                assertEquals(object.getAsJsonArray("morphNames").size(), ((java.util.List<?>) actual.fields().get("m_BlendShapeWeights")).size());
            }
        }
        System.out.println("Imported object provider matched Unity identities/transform/material/Morph slots: " + compared);
    }

    private static void assertVector(JsonArray expected, Map<?, ?> actual, boolean quaternion, String description) {
        String[] axes = quaternion ? new String[]{"x", "y", "z", "w"} : new String[]{"x", "y", "z"};
        double sign = 1;
        if (quaternion) {
            double dot = 0; for (int index = 0; index < axes.length; index++) dot += expected.get(index).getAsDouble() * ((Number) actual.get(axes[index])).doubleValue();
            if (dot < 0) sign = -1;
        }
        // Unity reconstructs tiny rest offsets/scales that Assimp snaps to zero/one (observed maxima 0.000237/0.000256).
        double tolerance = quaternion ? 2e-5 : 3e-4;
        for (int index = 0; index < axes.length; index++) assertEquals(expected.get(index).getAsDouble(), sign * ((Number) actual.get(axes[index])).doubleValue(), tolerance, description + " " + axes[index]);
    }

    private static void visit(AssimpNode node, String path, JsonArray nodes, Map<String, AssimpNode> hierarchy) {
        var entry = new JsonObject(); entry.addProperty("name", node.getName()); entry.addProperty("path", path);
        var meshes = new JsonArray(); for (int mesh : node.getMeshIndices()) meshes.add(mesh); entry.add("meshes", meshes);
        var matrix = new JsonArray(); for (float component : node.getTransformation().get(new float[16])) matrix.add(component);
        entry.add("matrix", matrix); nodes.add(entry); hierarchy.put(path, node);
        for (var child : node.getChildren()) visit(child, path.isEmpty() ? child.getName() : path + "/" + child.getName(), nodes, hierarchy);
    }
}
