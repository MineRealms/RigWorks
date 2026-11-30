package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.animation.PoseGraph;
import cn.minerealms.assimploader.animation.SkinBindPose;
import cn.minerealms.assimploader.model.AssimpNode;
import cn.minerealms.assimploader.model.AssimpScene;
import cn.minerealms.assimploader.util.CoordinateSystemConverter;
import cn.minerealms.rigworks.character.core.CharacterEquipmentDefinition;
import cn.minerealms.rigworks.character.core.CharacterProfile;
import cn.minerealms.rigworks.character.core.CharacterVisualConfig;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Authors ordinary avatar data from the pinned worker export; never mutates the imported model. */
public final class UnityWorkerAvatarAuthor {
    private static final List<String> ROLES = List.of("root", "body", "hips", "spine", "chest", "neck", "head",
            "left_shoulder", "right_shoulder", "left_upper_arm", "right_upper_arm", "left_forearm", "right_forearm",
            "left_hand", "right_hand", "left_thigh", "right_thigh", "left_shin", "right_shin", "left_foot", "right_foot");
    private static final Vector3f DOWN = new Vector3f(0, -1, 0);
    private static final Vector3f FORWARD = new Vector3f(0, 0, -1);
    private static final float FRAME_TOLERANCE = 2e-4f;

    public record Result(CharacterVisualConfig visual, JsonObject provenance) {
        public Result { Objects.requireNonNull(visual); provenance = Objects.requireNonNull(provenance).deepCopy(); }
        @Override public JsonObject provenance() { return provenance.deepCopy(); }
    }

    private UnityWorkerAvatarAuthor() {}

    public static Result author(AssimpScene scene, JsonObject report, String modelResource, String modelHash) {
        Objects.requireNonNull(scene, "Imported Unity scene"); Objects.requireNonNull(report, "Unity worker report");
        validateReport(report, modelHash);
        if (scene.getSourceCoordinateSystem() != CoordinateSystemConverter.CoordinateSystem.OPENGL_RIGHT_HANDED)
            throw invalid("Expected a glTF scene imported with automatic coordinate conversion");
        if (scene.getMeshes().stream().noneMatch(mesh -> !mesh.getBoneOffsets().isEmpty()))
            throw invalid("A skinned Humanoid export is required");
        for (var mesh : scene.getMeshes()) mesh.getBoneOffsets().forEach((name, offset) -> affineFrame(offset, "inverse bind " + name));

        var nodes = new LinkedHashMap<String, AssimpNode>();
        var parents = new IdentityHashMap<AssimpNode, AssimpNode>();
        collect(scene.getRootNode(), null, nodes, parents);
        var bindings = object(report, "humanoid");
        if (!Set.copyOf(ROLES).equals(bindings.keySet()))
            throw invalid("Expected all 21 worker Humanoid roles, without additional roles");
        var names = new LinkedHashMap<String, String>();
        var anatomy = new java.util.HashSet<String>();
        for (String role : ROLES) {
            String name = text(object(bindings, role), "node");
            if (!nodes.containsKey(name)) throw invalid("Missing Humanoid node for " + role + ": " + name);
            if (!role.equals("root") && !role.equals("body") && !anatomy.add(name))
                throw invalid("Anatomical roles share an ambiguous node: " + name);
            names.put(role, name);
        }

        var original = SkinBindPose.locals(scene);
        var locals = new LinkedHashMap<String, Matrix4f>();
        original.forEach((name, matrix) -> locals.put(name, new Matrix4f(matrix)));
        var graph = new PoseGraph(scene.getRootNode(), locals);
        for (var role : names.entrySet()) {
            for (AssimpNode node = nodes.get(role.getValue()); node != null; node = parents.get(node))
                affineFrame(graph.local(node.getName()), "bind local " + node.getName());
            affineFrame(graph.global(role.getValue()), "bind global " + role.getKey());
            requireAncestor(graph, names.get("root"), role.getValue(), "root -> " + role.getKey());
            if (!role.getKey().equals("root")) requireAncestor(graph, names.get("body"), role.getValue(), "body -> " + role.getKey());
        }
        for (var mesh : scene.getMeshes()) for (String bone : mesh.getBoneOffsets().keySet())
            requireAncestor(graph, names.get("root"), bone, "root -> weighted bone " + bone);
        for (String[] chain : new String[][]{{"hips", "spine", "chest", "neck", "head"},
                {"chest", "left_shoulder", "left_upper_arm", "left_forearm", "left_hand"},
                {"chest", "right_shoulder", "right_upper_arm", "right_forearm", "right_hand"},
                {"hips", "left_thigh", "left_shin", "left_foot"}, {"hips", "right_thigh", "right_shin", "right_foot"}}) {
            for (int i = 1; i < chain.length; i++) requireAncestor(graph, names.get(chain[i - 1]), names.get(chain[i]),
                    chain[i - 1] + " -> " + chain[i]);
        }

        var corrections = new LinkedHashMap<String, CharacterProfile.Rotation>();
        var calibrated = new JsonArray();
        // Evaluate each child after its parent correction so both segments, not only the wrist, point down.
        for (String side : List.of("left", "right")) {
            calibrateArm(graph, original, names, corrections, calibrated, side + "_upper_arm", side + "_forearm");
            calibrateArm(graph, original, names, corrections, calibrated, side + "_forearm", side + "_hand");
        }
        var humanoid = new LinkedHashMap<String, CharacterProfile.HumanoidBone>();
        names.forEach((role, node) -> humanoid.put(role, new CharacterProfile.HumanoidBone(node,
                CharacterProfile.Rotation.IDENTITY, corrections.getOrDefault(role, CharacterProfile.Rotation.IDENTITY))));
        frame(graph.global(names.get("head")), "head calibration frame");
        var headLocalForward = orientation(graph.global(names.get("head"))).invert().transform(new Vector3f(FORWARD)).normalize();
        var look = new CharacterProfile.HeadLook(true, new CharacterProfile.Direction(headLocalForward.x, headLocalForward.y,
                headLocalForward.z), 75, 60);
        var profile = new CharacterProfile(modelResource, 1, humanoid, Map.of(), null, .12, .01, look,
                null, 180, null, CharacterProfile.Timing.DEFAULT);
        var visual = new CharacterVisualConfig(profile, CharacterEquipmentDefinition.defaults(profile),
                CharacterVisualConfig.Transform.IDENTITY, modelHash, null, null,
                new CharacterVisualConfig.Options(false, false, true, false));

        var provenance = new JsonObject();
        provenance.addProperty("format", "rigworks.unity-calibration"); provenance.addProperty("version", 1);
        provenance.addProperty("algorithm", "skin-bind-arms-down-v1");
        provenance.addProperty("workerVersion", text(report, "workerVersion"));
        provenance.addProperty("modelSha256", modelHash);
        provenance.addProperty("targetHeight", number(object(report, "normalization"), "targetHeight"));
        provenance.addProperty("profileScale", 1); provenance.addProperty("sourceModelMutated", false);
        provenance.addProperty("referencePose", "AssimpLoader.SkinBindPose");
        provenance.addProperty("morphPolicy", "preserve_imported_glb_neutral_weights");
        provenance.addProperty("bodyActionPolicy", "no_clip_mapping_use_DEFAULT_or_native");
        provenance.add("calibratedArms", calibrated); provenance.add("headLocalForward", vector(headLocalForward));
        provenance.add("modelForward", vector(FORWARD)); provenance.addProperty("modelYawDegrees", 180);
        var limits = new JsonArray();
        for (String limit : List.of("UNVERIFIED_LIVE: Minecraft player poses and rendering",
                "UNVERIFIED_CONTACT: hands, feet, clothing and equipment fit",
                "UNCONVERTED: VRChat controllers, contacts and PhysBones",
                "PRESERVED: source wrist twist, finger pose, leg and shoe bind orientation",
                "PRESERVED: nonuniform scales outside calibrated arm/head frames require pose review")) limits.add(limit);
        provenance.add("limits", limits);
        return new Result(visual, provenance);
    }

    private static void calibrateArm(PoseGraph graph, Map<String, Matrix4f> original, Map<String, String> names,
                                     Map<String, CharacterProfile.Rotation> corrections, JsonArray provenance,
                                     String role, String childRole) {
        String node = names.get(role), child = names.get(childRole);
        frame(graph.global(node), "arm calibration global " + role);
        frame(graph.local(node), "arm calibration local " + role);
        var direction = graph.position(child).sub(graph.position(node));
        float length = direction.length();
        if (!Float.isFinite(length) || length < 1e-5f) throw invalid("Degenerate arm segment: " + role);
        var sourceLocal = original.get(node);
        graph.rotateModel(node, new Quaternionf().rotationTo(direction.normalize(), DOWN));
        var corrected = graph.local(node);
        var rotation = orientation(sourceLocal).invert().mul(orientation(corrected)).normalize();
        var value = new CharacterProfile.Rotation(rotation.x, rotation.y, rotation.z, rotation.w);
        corrections.put(role, value);
        // Native calibration is strictly a local post-rotation; retain the original translation and scale.
        graph.setLocal(node, new Matrix4f().translationRotateScale(sourceLocal.getTranslation(new Vector3f()),
                orientation(sourceLocal).mul(value.quaternion()), sourceLocal.getScale(new Vector3f())));
        float calibratedLength = graph.position(child).distance(graph.position(node));
        float directionError = graph.position(child).sub(graph.position(node)).normalize().distance(DOWN);
        if (directionError > 5e-4f || Math.abs(calibratedLength - length) > 2e-5f * Math.max(1, length))
            throw invalid("Arm calibration changed the segment length or failed to align: " + role);
        var entry = new JsonObject(); entry.addProperty("role", role); entry.addProperty("length", length);
        entry.addProperty("calibratedLength", calibratedLength); entry.addProperty("directionError", directionError);
        provenance.add(entry);
    }

    private static void validateReport(JsonObject report, String modelHash) {
        if (!"rigworks.unity-source".equals(text(report, "format")) || number(report, "version") != 1)
            throw invalid("Unsupported Unity worker report");
        if (!"0.2.0".equals(text(report, "workerVersion"))
                || !"UnityGLTF".equals(text(object(report, "exporter"), "name"))
                || !"2.25.1".equals(text(object(report, "exporter"), "version")))
            throw invalid("Unsupported worker/exporter version; coordinate conversion must be reviewed");
        for (var expected : Map.of("coordinates", "gltf_2_right_handed", "units", "source_unity_units",
                "sourceLocalForward", "+Z_before_exporter_conversion", "neutralRotationSpace", "gltf_current_local_xyzw").entrySet())
            if (!expected.getValue().equals(text(report, expected.getKey()))) throw invalid("Unsupported " + expected.getKey());
        if (!bool(report, "rootTranslationRemoved") || !bool(report, "targetHeightApplied"))
            throw invalid("Worker model must have its root translation removed and target height applied");
        if (modelHash == null || !modelHash.matches("[a-f0-9]{64}") || !modelHash.equals(text(report, "modelSha256")))
            throw invalid("Worker report does not match the model SHA-256");
        var normalization = object(report, "normalization");
        double target = number(normalization, "targetHeight"), source = number(normalization, "sourceHeight"),
                scale = number(normalization, "uniformScale");
        number(normalization, "feetOffset");
        if (target < .001 || target > 100 || source <= 1e-6 || scale <= 1e-6
                || Math.abs(source * scale - target) > 2e-4 * target
                || !"export_copy_before_handedness_conversion".equals(text(normalization, "space")))
            throw invalid("Invalid normalized Unity worker dimensions");
    }

    private static void collect(AssimpNode node, AssimpNode parent, Map<String, AssimpNode> nodes,
                                IdentityHashMap<AssimpNode, AssimpNode> parents) {
        if (node == null) throw invalid("Worker export has no scene root");
        if (node.getName().isBlank() || nodes.putIfAbsent(node.getName(), node) != null)
            throw invalid("Empty or ambiguous scene node: " + node.getName());
        parents.put(node, parent);
        for (var child : node.getChildren()) collect(child, node, nodes, parents);
    }

    private static void requireAncestor(PoseGraph graph, String parent, String child, String label) {
        if (!graph.contains(parent) || !graph.contains(child) || !graph.isAncestor(parent, child))
            throw invalid("Invalid Humanoid ancestry: " + label);
    }

    private static void affineFrame(Matrix4f matrix, String label) {
        float determinant = matrix.determinant();
        if (!matrix.isFinite() || !Float.isFinite(determinant) || determinant <= 1e-12f || Math.abs(matrix.m03()) > FRAME_TOLERANCE
                || Math.abs(matrix.m13()) > FRAME_TOLERANCE || Math.abs(matrix.m23()) > FRAME_TOLERANCE
                || Math.abs(matrix.m33() - 1) > FRAME_TOLERANCE) throw invalid("Non-finite, reflected or singular " + label);
    }

    private static void frame(Matrix4f matrix, String label) {
        affineFrame(matrix, label);
        var x = matrix.getColumn(0, new Vector3f()); var y = matrix.getColumn(1, new Vector3f()); var z = matrix.getColumn(2, new Vector3f());
        float sx = x.length(), sy = y.length(), sz = z.length(), largest = Math.max(sx, Math.max(sy, sz));
        if (!Float.isFinite(largest) || Math.min(sx, Math.min(sy, sz)) < 1e-6f || Math.abs(sx - sy) > FRAME_TOLERANCE * largest
                || Math.abs(sx - sz) > FRAME_TOLERANCE * largest
                || Math.abs(x.dot(y) / (sx * sy)) > FRAME_TOLERANCE
                || Math.abs(x.dot(z) / (sx * sz)) > FRAME_TOLERANCE
                || Math.abs(y.dot(z) / (sy * sz)) > FRAME_TOLERANCE)
            throw invalid("Nonuniform or sheared " + label);
    }

    private static Quaternionf orientation(Matrix4f matrix) {
        return matrix.getUnnormalizedRotation(new Quaternionf()).normalize();
    }

    private static JsonObject object(JsonObject value, String field) {
        JsonElement element = value.get(field);
        if (element == null || !element.isJsonObject()) throw invalid("Expected object: " + field);
        return element.getAsJsonObject();
    }
    private static String text(JsonObject value, String field) {
        JsonElement element = value.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString() || element.getAsString().isBlank())
            throw invalid("Expected nonempty text: " + field);
        return element.getAsString();
    }
    private static double number(JsonObject value, String field) {
        JsonElement element = value.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()
                || !Double.isFinite(element.getAsDouble())) throw invalid("Expected finite number: " + field);
        return element.getAsDouble();
    }
    private static boolean bool(JsonObject value, String field) {
        JsonElement element = value.get(field);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean()) throw invalid("Expected boolean: " + field);
        return element.getAsBoolean();
    }
    private static JsonArray vector(Vector3f value) {
        var result = new JsonArray(); result.add(value.x); result.add(value.y); result.add(value.z); return result;
    }
    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException("Unity avatar: " + message); }
}
