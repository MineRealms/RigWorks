package cn.minerealms.rigworks.unity.model;

import cn.minerealms.assimploader.model.AssimpNode;
import cn.minerealms.assimploader.model.AssimpScene;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Supplies deterministic imported FBX objects to the effective-Prefab resolver. */
public final class UnityImportedModel {
    public record Binding(String path, AssimpNode node, List<Integer> primitives, List<String> morphNames) {
        public Binding { primitives = List.copyOf(primitives); morphNames = List.copyOf(morphNames); }
    }
    public record Result(Map<Long, UnityAssetGraph.UnityObject> objects, Map<Long, Binding> bindings, double globalScale) {
        public Result { objects = Collections.unmodifiableMap(new LinkedHashMap<>(objects)); bindings = Collections.unmodifiableMap(new LinkedHashMap<>(bindings)); }
    }
    private UnityImportedModel() {}

    public static Result build(UnityAssetGraph.Asset asset, AssimpScene scene, FbxModelMetadata.Index metadata,
                               BooleanSupplier cancelled) throws IOException {
        if (!(asset.metadata().get("ModelImporter") instanceof Map<?, ?> importer)) throw new IOException("Missing ModelImporter metadata: " + asset.entry().assetPath());
        if (!(importer.get("meshes") instanceof Map<?, ?> meshSettings) || number(meshSettings, "fileIdsGeneration", -1) != 2)
            throw new IOException("Unsupported FBX identity generation; expected fileIdsGeneration=2: " + asset.entry().assetPath());
        double globalScale = number(meshSettings, "globalScale", 1);
        if (!Double.isFinite(globalScale) || globalScale <= 0 || globalScale > 1000) throw new IOException("Invalid ModelImporter globalScale");
        if (importer.get("animations") instanceof Map<?, ?> animations && number(animations, "optimizeGameObjects", 0) != 0)
            throw new IOException("Optimized FBX hierarchy requires an explicit supported importer policy: " + asset.entry().assetPath());
        String guid = asset.entry().guid(); String file = asset.entry().assetPath();
        String rootName = file.substring(file.lastIndexOf('/') + 1); rootName = rootName.substring(0, rootName.lastIndexOf('.'));
        var objects = new LinkedHashMap<Long, UnityAssetGraph.UnityObject>(); var bindings = new LinkedHashMap<Long, Binding>();
        var nodes = new LinkedHashMap<String, AssimpNode>(); var names = new LinkedHashMap<String, String>();
        collect(scene.getRootNode(), "", nodes, names, cancelled, 0);
        for (var entry : nodes.entrySet()) {
            check(cancelled); String path = entry.getKey(); AssimpNode node = entry.getValue();
            String name = path.isEmpty() ? rootName : node.getName();
            long go = UnityModelIdentities.gameObject(path), transform = UnityModelIdentities.transform(path);
            var components = new ArrayList<Map<String, Object>>(); components.add(Map.of("component", ref(guid, transform)));
            var primitiveIndices = new ArrayList<Integer>(); for (int index : node.getMeshIndices()) primitiveIndices.add(index);
            var morphNames = metadata.morphNames().getOrDefault(path, List.of());
            var binding = new Binding(path, node, primitiveIndices, morphNames);
            bindings.put(go, binding); bindings.put(transform, binding);
            var local = node.getTransformation(); var translation = local.getTranslation(new Vector3f()).mul((float) globalScale);
            var rotation = local.getUnnormalizedRotation(new Quaternionf()).normalize(); var scale = local.getScale(new Vector3f());
            if (!translation.isFinite() || !rotation.isFinite() || !scale.isFinite()) throw new IOException("Non-finite FBX transform: " + path);
            var fields = new LinkedHashMap<String, Object>();
            fields.put("m_GameObject", ref(guid, go)); fields.put("m_LocalPosition", vector(translation));
            fields.put("m_LocalRotation", Map.of("x", rotation.x, "y", rotation.y, "z", rotation.z, "w", rotation.w));
            fields.put("m_LocalScale", vector(scale));
            String parent = path.contains("/") ? path.substring(0, path.lastIndexOf('/')) : "";
            fields.put("m_Father", ref(guid, path.isEmpty() ? 0 : UnityModelIdentities.transform(parent)));
            var children = new ArrayList<Map<String, Object>>();
            for (var child : node.getChildren()) children.add(ref(guid, UnityModelIdentities.transform(path.isEmpty() ? child.getName() : path + "/" + child.getName())));
            fields.put("m_Children", children); put(objects, 4, transform, "Transform", fields);
            if (!primitiveIndices.isEmpty()) {
                boolean skinned = primitiveIndices.stream().anyMatch(index -> !scene.getMeshes().get(index).getBoneOffsets().isEmpty()
                        || !scene.getMeshes().get(index).getMorphTargets().isEmpty());
                String type = skinned ? "SkinnedMeshRenderer" : "MeshRenderer";
                long renderer = UnityModelIdentities.component(path, type), meshId = UnityModelIdentities.subAsset("Mesh", name);
                components.add(Map.of("component", ref(guid, renderer))); bindings.put(renderer, binding); bindings.put(meshId, binding);
                var rendererFields = new LinkedHashMap<String, Object>(); rendererFields.put("m_GameObject", ref(guid, go));
                rendererFields.put("m_Enabled", 1); rendererFields.put("m_Mesh", ref(guid, meshId));
                var materials = new ArrayList<Map<String, Object>>(); var bones = new java.util.LinkedHashSet<String>();
                for (int index : primitiveIndices) {
                    var mesh = scene.getMeshes().get(index); var material = scene.getMaterials().get(mesh.getMaterialIndex());
                    long materialId = UnityModelIdentities.subAsset("Material", material.getName());
                    materials.add(ref(guid, materialId));
                    if (!objects.containsKey(materialId)) put(objects, 21, materialId, "Material", Map.of("m_Name", material.getName()));
                    bones.addAll(mesh.getBoneOffsets().keySet());
                }
                rendererFields.put("m_Materials", materials);
                if (skinned) {
                    var boneRefs = new ArrayList<Map<String, Object>>();
                    for (String bone : bones) {
                        if (names.get(bone) == null) throw new IOException("Ambiguous or missing FBX skin bone: " + bone);
                        boneRefs.add(ref(guid, UnityModelIdentities.transform(names.get(bone))));
                    }
                    rendererFields.put("m_Bones", boneRefs);
                    rendererFields.put("m_BlendShapeWeights", new ArrayList<>(metadata.morphDefaults().getOrDefault(path, List.of())));
                } else {
                    long filter = UnityModelIdentities.component(path, "MeshFilter");
                    components.add(Map.of("component", ref(guid, filter))); bindings.put(filter, binding);
                    put(objects, 33, filter, "MeshFilter", Map.of("m_GameObject", ref(guid, go), "m_Mesh", ref(guid, meshId)));
                }
                put(objects, skinned ? 137 : 23, renderer, type, rendererFields);
                put(objects, 43, meshId, "Mesh", Map.of("m_Name", name));
            }
            if (path.isEmpty() && number(importer, "animationType", 0) >= 2) {
                long animator = UnityModelIdentities.component(path, "Animator");
                components.add(Map.of("component", ref(guid, animator))); bindings.put(animator, binding);
                put(objects, 95, animator, "Animator", Map.of("m_GameObject", ref(guid, go), "m_Enabled", 1, "m_Avatar", ref(guid, 9000000)));
                put(objects, 90, 9000000, "Avatar", Map.of("m_Name", rootName + "Avatar"));
            }
            put(objects, 1, go, "GameObject", Map.of("m_Name", name, "m_IsActive", 1, "m_Component", components));
        }
        return new Result(objects, bindings, globalScale);
    }

    private static void collect(AssimpNode node, String path, Map<String, AssimpNode> nodes, Map<String, String> names,
                                BooleanSupplier cancelled, int depth) throws IOException {
        check(cancelled);
        if (depth > 128 || nodes.size() >= 100_000 || nodes.putIfAbsent(path, node) != null || node.getName().contains("_$AssimpFbx$_"))
            throw new IOException("Unsupported or ambiguous FBX hierarchy: " + path);
        if (names.containsKey(node.getName())) names.put(node.getName(), null); else names.put(node.getName(), path);
        for (var child : node.getChildren()) collect(child, path.isEmpty() ? child.getName() : path + "/" + child.getName(), nodes, names, cancelled, depth + 1);
    }
    private static Map<String, Object> vector(Vector3f value) { return Map.of("x", value.x, "y", value.y, "z", value.z); }
    private static double number(Map<?, ?> source, String key, double fallback) throws IOException {
        Object value = source.get(key); if (value == null) return fallback;
        try { double result = value instanceof Number number ? number.doubleValue() : Double.parseDouble(value.toString());
            if (Double.isFinite(result)) return result;
        } catch (NumberFormatException ignored) { }
        throw new IOException("Invalid ModelImporter number " + key + ": " + value);
    }
    private static Map<String, Object> ref(String guid, long id) { return id == 0 ? Map.of("fileID", 0L) : Map.of("fileID", id, "guid", guid, "type", 3); }
    private static void put(Map<Long, UnityAssetGraph.UnityObject> objects, long type, long id, String name, Map<String, Object> fields) throws IOException {
        if (objects.putIfAbsent(id, new UnityAssetGraph.UnityObject(type, id, false, name, fields)) != null)
            throw new IOException("Duplicate imported Unity identity: " + type + " " + id);
    }
    private static void check(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Unity FBX indexing cancelled");
    }
}
