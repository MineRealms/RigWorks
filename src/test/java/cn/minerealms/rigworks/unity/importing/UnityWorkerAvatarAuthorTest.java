package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.animation.PoseGraph;
import cn.minerealms.assimploader.animation.SkinBindPose;
import cn.minerealms.assimploader.core.AssimpModelLoader;
import cn.minerealms.assimploader.core.ModelImportMode;
import cn.minerealms.assimploader.model.AssimpScene;
import cn.minerealms.rigworks.character.core.CharacterProfile;
import cn.minerealms.rigworks.character.core.CharacterVisualConfig;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class UnityWorkerAvatarAuthorTest {
    private static final String HASH = "ab".repeat(32);
    private static final List<String> ROLES = List.of("root", "body", "hips", "spine", "chest", "neck", "head",
            "left_shoulder", "right_shoulder", "left_upper_arm", "right_upper_arm", "left_forearm", "right_forearm",
            "left_hand", "right_hand", "left_thigh", "right_thigh", "left_shin", "right_shin", "left_foot", "right_foot");
    private static final int[] PARENTS = {-1, 0, 1, 2, 3, 4, 5, 4, 4, 7, 8, 9, 10, 11, 12, 2, 2, 15, 16, 17, 18};
    @TempDir Path temporary;
    private record Fixture(AssimpScene scene, JsonObject report) {}

    @Test void actualSkinBindCalibratesBothArmSegmentsWithoutChangingSourceDataOrMorphPolicy() throws Exception {
        var fixture = fixture(); var scene = fixture.scene();
        sceneNode(scene, "left_upper_arm").getTransformation().rotateZ(.4f);
        var original = SkinBindPose.locals(scene); var source = new PoseGraph(scene.getRootNode(), Map.of());
        var bind = new PoseGraph(scene.getRootNode(), original);
        assertTrue(source.position("left_hand").distance(bind.position("left_hand")) > .01,
                "Fixture node snapshot deliberately differs from the skin rest pose");
        var result = author(fixture);
        var profile = result.visual().profile();
        assertEquals(1, profile.scale()); assertEquals(180, profile.modelYawDegrees());
        assertEquals(21, profile.humanoid().size()); assertTrue(profile.animations().isEmpty());
        assertNull(result.visual().rig()); assertNull(result.visual().physics());
        assertFalse(result.visual().options().physics()); assertFalse(result.visual().options().handContacts());
        assertEquals(CharacterVisualConfig.Transform.IDENTITY, result.visual().transform());
        assertEquals("preserve_imported_glb_neutral_weights", result.provenance().get("morphPolicy").getAsString());
        assertEquals(result.visual().json(), CharacterVisualConfig.parse(result.visual().json()).json());

        var calibrated = calibrated(scene, profile);
        for (String side : List.of("left", "right")) for (String[] segment : List.of(
                new String[]{side + "_upper_arm", side + "_forearm"}, new String[]{side + "_forearm", side + "_hand"})) {
            var direction = calibrated.position(segment[1]).sub(calibrated.position(segment[0]));
            assertEquals(bind.position(segment[0]).distance(bind.position(segment[1])), direction.length(), 1e-5);
            assertEquals(0, direction.normalize().distance(new Vector3f(0, -1, 0)), 1e-5);
        }
        var face = calibrated.global("head").transformDirection(profile.headLook().forward().vector()).normalize();
        assertEquals(0, face.distance(new Vector3f(0, 0, -1)), 1e-5);
        assertTrue(profile.headLook().forward().vector().distance(new Vector3f(0, 0, -1)) > .1,
                "Head-local forward must be derived from the actual rotated head bind");
        assertEquals(0, source.position("left_hand").distance(new PoseGraph(scene.getRootNode(), Map.of()).position("left_hand")), 0);
        original.forEach((name, matrix) -> assertTrue(matrix.equals(SkinBindPose.locals(scene).get(name), 0), name));
        result.provenance().addProperty("mutated", true);
        assertFalse(result.provenance().has("mutated"));
    }

    @Test void rawCurrentLocalRotationsAreNotNativeCalibration() throws Exception {
        var fixture = fixture(); String expected = author(fixture).visual().json();
        fixture.report().getAsJsonObject("humanoid").entrySet().forEach(entry ->
                entry.getValue().getAsJsonObject().add("neutralRotation", floats(1, 2, 3, 4)));
        assertEquals(expected, author(fixture).visual().json());
    }

    @Test void missingUnknownAndAmbiguousHumanoidBindingsFailWithContext() throws Exception {
        var fixture = fixture();
        rejects(fixture, report -> report.getAsJsonObject("humanoid").remove("left_hand"), "21");
        rejects(fixture, report -> report.getAsJsonObject("humanoid").getAsJsonObject("head").addProperty("node", "missing"), "head");
        rejects(fixture, report -> report.getAsJsonObject("humanoid").getAsJsonObject("head").addProperty("node", "neck"), "ambiguous");
        rejects(fixture, report -> report.getAsJsonObject("humanoid").add("extra", new JsonObject()), "21");
        rejects(fixture, report -> report.getAsJsonObject("humanoid").getAsJsonObject("head").addProperty("node", 12), "node");
        sceneNode(fixture.scene(), "root").getChildren().add(sceneNode(fixture.scene(), "head"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> author(fixture)).getMessage().contains("ambiguous"));
    }

    @Test void rootAndLimbAncestryAreRequired() throws Exception {
        var fixture = fixture();
        rejects(fixture, report -> report.getAsJsonObject("humanoid").getAsJsonObject("root").addProperty("node", "head"), "ancestry");
        rejects(fixture, report -> {
            var roles = report.getAsJsonObject("humanoid");
            roles.getAsJsonObject("left_forearm").addProperty("node", "right_forearm");
            roles.getAsJsonObject("right_forearm").addProperty("node", "left_forearm");
        }, "ancestry");
    }

    @Test void unsupportedCoordinatesVersionsHashAndUnnormalizedReportsFail() throws Exception {
        var fixture = fixture();
        rejects(fixture, report -> report.addProperty("version", 2), "report");
        rejects(fixture, report -> report.addProperty("workerVersion", "0.3.0"), "version");
        rejects(fixture, report -> report.getAsJsonObject("exporter").addProperty("version", "9.0"), "version");
        rejects(fixture, report -> report.addProperty("coordinates", "unity_left_handed"), "coordinates");
        rejects(fixture, report -> report.addProperty("targetHeightApplied", false), "height");
        rejects(fixture, report -> report.addProperty("rootTranslationRemoved", false), "translation");
        rejects(fixture, report -> report.addProperty("targetHeightApplied", "true"), "boolean");
        rejects(fixture, report -> report.addProperty("modelSha256", "cd".repeat(32)), "SHA-256");
        rejects(fixture, report -> report.getAsJsonObject("normalization").addProperty("uniformScale", 2), "dimensions");
        rejects(fixture, report -> report.getAsJsonObject("normalization").addProperty("feetOffset", Double.NaN), "finite");
    }

    @Test void reflectedSingularOrNonuniformCalibrationFramesAreRejected() throws Exception {
        for (Vector3f scale : List.of(new Vector3f(-1, 1, 1), new Vector3f(2, 1, 1), new Vector3f(0, 1, 1))) {
            var fixture = fixture(); var offsets = fixture.scene().getMeshes().get(0).getBoneOffsets();
            assertFalse(offsets.isEmpty()); offsets.get("left_upper_arm").scale(scale);
            assertThrows(IllegalArgumentException.class, () -> author(fixture), scale.toString());
        }
    }

    @Test void nonuniformLegBindIsPreservedOutsideTheCalibrationFrames() throws Exception {
        var fixture = fixture();
        fixture.scene().getMeshes().get(0).getBoneOffsets().get("left_shin").scale(1, 1, 1.00667f);
        var before = new Matrix4f(SkinBindPose.locals(fixture.scene()).get("left_shin"));
        var result = author(fixture);
        assertEquals(CharacterProfile.Rotation.IDENTITY, result.visual().profile().bone("left_shin").nativeRotation());
        assertTrue(before.equals(SkinBindPose.locals(fixture.scene()).get("left_shin"), 0));
    }

    private static UnityWorkerAvatarAuthor.Result author(Fixture fixture) {
        return UnityWorkerAvatarAuthor.author(fixture.scene(), fixture.report(), "rigworks:models/test/avatar.glb", HASH);
    }
    private static void rejects(Fixture fixture, Consumer<JsonObject> change, String context) {
        var report = fixture.report().deepCopy(); change.accept(report);
        var error = assertThrows(IllegalArgumentException.class,
                () -> UnityWorkerAvatarAuthor.author(fixture.scene(), report, "rigworks:models/test/avatar.glb", HASH));
        assertTrue(error.getMessage().contains(context), error.getMessage());
    }
    private static cn.minerealms.assimploader.model.AssimpNode sceneNode(AssimpScene scene, String name) {
        return scene.getRootNode().find(name);
    }
    private static PoseGraph calibrated(AssimpScene scene, CharacterProfile profile) {
        var locals = new LinkedHashMap<String, Matrix4f>();
        SkinBindPose.locals(scene).forEach((name, local) -> locals.put(name, new Matrix4f(local)));
        profile.humanoid().values().forEach(bone -> {
            var source = locals.get(bone.node());
            locals.put(bone.node(), new Matrix4f().translationRotateScale(source.getTranslation(new Vector3f()),
                    source.getUnnormalizedRotation(new Quaternionf()).normalize().mul(bone.nativeRotation().quaternion()),
                    source.getScale(new Vector3f())));
        });
        return new PoseGraph(scene.getRootNode(), locals);
    }

    private Fixture fixture() throws Exception {
        float[][] points = {{0,0,0},{0,0,0},{0,1,0},{0,1.2f,0},{0,1.4f,0},{0,1.6f,0},{0,1.7f,0},
                {.1f,1.5f,0},{-.1f,1.5f,0},{.2f,1.5f,0},{-.2f,1.5f,0},{.5f,1.5f,0},{-.5f,1.5f,0},
                {.75f,1.5f,0},{-.75f,1.5f,0},{.1f,.9f,0},{-.1f,.9f,0},{.1f,.5f,0},{-.1f,.5f,0},{.1f,.1f,0},{-.1f,.1f,0}};
        var globals = new Matrix4f[ROLES.size()]; var nodes = new JsonArray();
        for (int i = 0; i < ROLES.size(); i++) {
            var orientation = new Quaternionf();
            if (i == 6) orientation.rotationYXZ(.35f, .9f, -.2f);
            else if (i >= 7) orientation.rotationXYZ(.13f * i, .17f * i, -.11f * i);
            globals[i] = new Matrix4f().translationRotateScale(new Vector3f(points[i]), orientation, new Vector3f(1));
            var local = PARENTS[i] < 0 ? new Matrix4f(globals[i]) : new Matrix4f(globals[PARENTS[i]]).invert().mul(globals[i]);
            var node = new JsonObject(); node.addProperty("name", ROLES.get(i));
            var captured = new Matrix4f(local);
            if (i == 9) captured.rotateZ(.3f);
            node.add("matrix", matrix(captured));
            var children = new JsonArray();
            for (int child = 0; child < PARENTS.length; child++) if (PARENTS[child] == i) children.add(child);
            if (i == 0) children.add(ROLES.size());
            if (!children.isEmpty()) node.add("children", children);
            nodes.add(node);
        }
        var meshNode = new JsonObject(); meshNode.addProperty("name", "mesh"); meshNode.addProperty("mesh", 0); meshNode.addProperty("skin", 0); nodes.add(meshNode);
        int count = ROLES.size(), positionBytes = count * 12, jointBytes = count * 8, weightBytes = count * 16, matrixBytes = count * 64;
        var data = ByteBuffer.allocate(positionBytes + jointBytes + weightBytes + matrixBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (var point : points) { data.putFloat(point[0]); data.putFloat(point[1]); data.putFloat(point[2]); }
        for (int i = 0; i < count; i++) { data.putShort((short)i); data.putShort((short)0); data.putShort((short)0); data.putShort((short)0); }
        for (int i = 0; i < count; i++) { data.putFloat(1); data.putFloat(0); data.putFloat(0); data.putFloat(0); }
        for (var global : globals) for (float value : new Matrix4f(global).invert().get(new float[16])) data.putFloat(value);
        var gltf = new JsonObject(); var asset = new JsonObject(); asset.addProperty("version", "2.0"); gltf.add("asset", asset);
        gltf.add("nodes", nodes); var scene = new JsonObject(); scene.add("nodes", ints(0)); var scenes = new JsonArray(); scenes.add(scene); gltf.add("scenes", scenes); gltf.addProperty("scene", 0);
        var buffer = new JsonObject(); buffer.addProperty("byteLength", data.capacity());
        buffer.addProperty("uri", "data:application/octet-stream;base64," + Base64.getEncoder().encodeToString(data.array()));
        var buffers = new JsonArray(); buffers.add(buffer); gltf.add("buffers", buffers);
        var views = new JsonArray(); int offset = 0;
        for (int bytes : new int[]{positionBytes, jointBytes, weightBytes, matrixBytes}) {
            var view = new JsonObject(); view.addProperty("buffer", 0); view.addProperty("byteOffset", offset); view.addProperty("byteLength", bytes); views.add(view); offset += bytes;
        }
        gltf.add("bufferViews", views); var accessors = new JsonArray();
        for (int i = 0; i < 4; i++) {
            var accessor = new JsonObject(); accessor.addProperty("bufferView", i); accessor.addProperty("componentType", i == 1 ? 5123 : 5126);
            accessor.addProperty("count", count); accessor.addProperty("type", i == 0 ? "VEC3" : i == 3 ? "MAT4" : "VEC4");
            if (i == 0) { accessor.add("min", floats(-.75f,0,0)); accessor.add("max", floats(.75f,1.7f,0)); }
            accessors.add(accessor);
        }
        gltf.add("accessors", accessors); var primitive = new JsonObject(); var attributes = new JsonObject();
        attributes.addProperty("POSITION", 0); attributes.addProperty("JOINTS_0", 1); attributes.addProperty("WEIGHTS_0", 2);
        primitive.add("attributes", attributes); var primitives = new JsonArray(); primitives.add(primitive); var mesh = new JsonObject(); mesh.add("primitives", primitives);
        var meshes = new JsonArray(); meshes.add(mesh); gltf.add("meshes", meshes);
        var skin = new JsonObject(); skin.addProperty("inverseBindMatrices", 3); skin.addProperty("skeleton", 0);
        var joints = new JsonArray(); for (int i = 0; i < count; i++) joints.add(i); skin.add("joints", joints);
        var skins = new JsonArray(); skins.add(skin); gltf.add("skins", skins);
        Path path = temporary.resolve("fixture-" + System.nanoTime() + ".gltf"); Files.writeString(path, gltf.toString());

        var report = new JsonObject(); report.addProperty("format", "rigworks.unity-source"); report.addProperty("version", 1);
        report.addProperty("workerVersion", "0.2.0"); report.addProperty("coordinates", "gltf_2_right_handed"); report.addProperty("units", "source_unity_units");
        report.addProperty("sourceLocalForward", "+Z_before_exporter_conversion"); report.addProperty("neutralRotationSpace", "gltf_current_local_xyzw");
        report.addProperty("targetHeightApplied", true); report.addProperty("rootTranslationRemoved", true); report.addProperty("modelSha256", HASH);
        var exporter = new JsonObject(); exporter.addProperty("name", "UnityGLTF"); exporter.addProperty("version", "2.25.1"); report.add("exporter", exporter);
        var normalization = new JsonObject(); normalization.addProperty("targetHeight", 1.85); normalization.addProperty("sourceHeight", 1.85);
        normalization.addProperty("uniformScale", 1); normalization.addProperty("feetOffset", 0); normalization.addProperty("space", "export_copy_before_handedness_conversion"); report.add("normalization", normalization);
        var roles = new JsonObject(); for (String role : ROLES) { var binding = new JsonObject(); binding.addProperty("node", role); roles.add(role, binding); } report.add("humanoid", roles);
        return new Fixture(new AssimpModelLoader().loadModel(path, ModelImportMode.DYNAMIC), report);
    }

    private static JsonArray matrix(Matrix4f matrix) { return floats(matrix.get(new float[16])); }
    private static JsonArray floats(float... values) { var array = new JsonArray(); for (float value : values) array.add(value); return array; }
    private static JsonArray ints(int... values) { var array = new JsonArray(); for (int value : values) array.add(value); return array; }
}
