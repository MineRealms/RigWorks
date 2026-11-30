package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.model.AssimpNode;
import cn.minerealms.assimploader.model.AssimpScene;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;

import java.io.IOException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** ModelImporter semantics read from source metadata, independent of the Unity Editor. */
public record UnityModelMetadata(double globalScale, boolean useFileScale, boolean bakeAxisConversion,
                                 boolean optimizeGameObjects, int animationType,
                                 Map<String, String> humanBones) {
    private static final Map<String, String> ROLES = Map.ofEntries(
            Map.entry("hips", "Hips"), Map.entry("spine", "Spine"), Map.entry("chest", "Chest"),
            Map.entry("neck", "Neck"), Map.entry("head", "Head"),
            Map.entry("left_shoulder", "LeftShoulder"), Map.entry("right_shoulder", "RightShoulder"),
            Map.entry("left_upper_arm", "LeftUpperArm"), Map.entry("right_upper_arm", "RightUpperArm"),
            Map.entry("left_forearm", "LeftLowerArm"), Map.entry("right_forearm", "RightLowerArm"),
            Map.entry("left_hand", "LeftHand"), Map.entry("right_hand", "RightHand"),
            Map.entry("left_thigh", "LeftUpperLeg"), Map.entry("right_thigh", "RightUpperLeg"),
            Map.entry("left_shin", "LeftLowerLeg"), Map.entry("right_shin", "RightLowerLeg"),
            Map.entry("left_foot", "LeftFoot"), Map.entry("right_foot", "RightFoot"));

    public UnityModelMetadata {
        if (!Double.isFinite(globalScale) || globalScale <= 0 || globalScale > 1_000_000)
            throw new IllegalArgumentException("Invalid ModelImporter globalScale");
        if (animationType < 0 || animationType > 3) throw new IllegalArgumentException("Invalid ModelImporter animationType");
        humanBones = Collections.unmodifiableMap(new LinkedHashMap<>(humanBones));
    }

    public static UnityModelMetadata read(UnityAssetGraph.Asset asset) throws IOException {
        if (asset.kind() != UnityAssetGraph.Kind.MODEL) throw new IOException("Expected a Unity model asset: " + asset.entry().assetPath());
        try {
            var importer = map(asset.metadata().get("ModelImporter"), "ModelImporter");
            var meshes = importer.containsKey("meshes") ? map(importer.get("meshes"), "ModelImporter.meshes") : importer;
            var animations = importer.containsKey("animations") ? map(importer.get("animations"), "ModelImporter.animations") : importer;
            var bones = new LinkedHashMap<String, String>();
            Object description = importer.get("humanDescription");
            if (description instanceof Map<?, ?> human) {
                Object definitions = human.get("human");
                if (definitions != null && !(definitions instanceof List<?>)) throw new IllegalArgumentException("humanDescription.human must be an array");
                if (definitions instanceof List<?> list) for (Object value : list) {
                    var bone = map(value, "humanDescription.human[]");
                    String role = text(bone.get("humanName"), "humanName"), node = text(bone.get("boneName"), "boneName");
                    if (bones.putIfAbsent(role, node) != null) throw new IllegalArgumentException("Duplicate Humanoid role: " + role);
                }
            }
            return new UnityModelMetadata(number(meshes, "globalScale", 1), flag(meshes, "useFileScale", true),
                    flag(meshes, "bakeAxisConversion", false), flag(animations, "optimizeGameObjects", false),
                    integer(importer, "animationType", 2), bones);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid ModelImporter metadata asset=" + asset.entry().assetPath() + ": " + invalid.getMessage(), invalid);
        }
    }

    /** Maps exact source names through a producer's node-renaming table; never guesses by spelling. */
    public Map<String, String> humanoid(AssimpScene scene, Map<String, String> exportedNames) throws IOException {
        if (humanBones.isEmpty()) throw new IOException("ModelImporter has no Humanoid mapping; calibrate this model before importing it as an avatar");
        var nodes = new LinkedHashMap<String, AssimpNode>();
        var parents = new IdentityHashMap<AssimpNode, AssimpNode>();
        collect(scene.getRootNode(), null, nodes, parents);
        var result = new LinkedHashMap<String, String>();
        for (var role : ROLES.entrySet()) {
            String source = humanBones.get(role.getValue());
            if (source == null && role.getKey().equals("chest")) source = humanBones.get("UpperChest");
            if (source == null) throw new IOException("ModelImporter is missing Humanoid role " + role.getValue());
            String target = exportedNames.getOrDefault(source, source);
            if (!nodes.containsKey(target)) throw new IOException("Humanoid role " + role.getValue() + " references missing imported bone " + source);
            result.put(role.getKey(), target);
        }
        String root = scene.getRootNode().getName();
        result.put("root", root); result.put("body", root);
        return Collections.unmodifiableMap(result);
    }

    private static void collect(AssimpNode node, AssimpNode parent, Map<String, AssimpNode> nodes,
                                IdentityHashMap<AssimpNode, AssimpNode> parents) throws IOException {
        if (node == null || nodes.size() >= 200_000) throw new IOException("Missing or oversized imported Unity node tree");
        if (parents.containsKey(node) || node.getName().isBlank() || nodes.putIfAbsent(node.getName(), node) != null)
            throw new IOException("Ambiguous or cyclic imported Unity node: " + node.getName());
        parents.put(node, parent);
        for (var child : node.getChildren()) collect(child, node, nodes, parents);
    }

    private static Map<?, ?> map(Object value, String label) {
        if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("Expected " + label + " object");
        return map;
    }
    private static String text(Object value, String label) {
        if (!(value instanceof String text) || text.isBlank() || text.length() > 4096)
            throw new IllegalArgumentException("Expected " + label + " text");
        return text;
    }
    private static double number(Map<?, ?> fields, String key, double fallback) {
        if (!fields.containsKey(key)) return fallback;
        Object value = fields.get(key);
        double result;
        try { result = value instanceof Number number ? number.doubleValue() : Double.parseDouble((String) value); }
        catch (RuntimeException invalid) { throw new IllegalArgumentException("Expected numeric " + key); }
        if (!Double.isFinite(result)) throw new IllegalArgumentException("Expected finite " + key);
        return result;
    }
    private static int integer(Map<?, ?> fields, String key, int fallback) {
        double value = number(fields, key, fallback);
        if (value != Math.rint(value) || value < Integer.MIN_VALUE || value > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Expected integer " + key);
        return (int) value;
    }
    private static boolean flag(Map<?, ?> fields, String key, boolean fallback) {
        if (!fields.containsKey(key)) return fallback;
        Object value = fields.get(key);
        if (value instanceof Boolean flag) return flag;
        int flag = integer(fields, key, -1);
        if (flag != 0 && flag != 1) throw new IllegalArgumentException("Expected binary " + key);
        return flag == 1;
    }
}
