package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.animation.PoseSnapshot;
import cn.minerealms.assimploader.animation.SkinnedMeshProcessor;
import cn.minerealms.assimploader.core.AssimpModelLoader;
import cn.minerealms.assimploader.core.ModelImportMode;
import cn.minerealms.assimploader.model.AssimpMesh;
import cn.minerealms.assimploader.model.AssimpScene;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class UnitySceneGlbWriterTest {
    @TempDir Path directory;

    @Test void parsedMorphClipsRoundTripWithTheCorrectPrimitiveAndDefaultWeights() throws Exception {
        var source=fixture(false);
        var curve=new UnityMorphAnimationParser.Curve("body","Smile",List.of(
                new UnityMorphAnimationParser.Key(0,0,100,100),new UnityMorphAnimationParser.Key(1,100,100,100)));
        var clip=new UnityMorphAnimationParser.Clip("Smile",1,List.of(curve));
        var options=new UnitySceneGlbWriter.Options(Map.of(),0,false,UnitySceneGlbWriter.Limits.defaults(),List.of(clip));
        Path output=directory.resolve("animated/model.glb");UnitySceneGlbWriter.write(source,output,options,()->false);
        var doc=document(output);assertEquals(1,doc.getAsJsonArray("animations").size());
        var target=doc.getAsJsonArray("animations").get(0).getAsJsonObject().getAsJsonArray("channels")
                .get(0).getAsJsonObject().getAsJsonObject("target");
        assertEquals("weights",target.get("path").getAsString());
        assertEquals("body",doc.getAsJsonArray("nodes").get(target.get("node").getAsInt()).getAsJsonObject().get("name").getAsString());
        var restored=new AssimpModelLoader().loadModel(output,ModelImportMode.DYNAMIC);
        assertEquals(1,restored.getAnimations().size());
        var animation=restored.getAnimations().get(0);assertFalse(animation.getMorphChannels().isEmpty());
        assertEquals(.5f,animation.getMorphChannels().get(0).sample(animation.getTicksPerSecond()*.5,1)[0],1e-5);
    }

    @Test void sourceImportAndRoundTripPreserveDistinctMorphsOnIdenticalBindVertices() throws Exception {
        var input = fixture(false);
        var doc = JsonParser.parseString(Files.readString(input.getSourcePath())).getAsJsonObject();
        var buffer = doc.getAsJsonArray("buffers").get(0).getAsJsonObject();
        String uri = buffer.get("uri").getAsString();
        byte[] bytes = Base64.getDecoder().decode(uri.substring(uri.indexOf(',') + 1));
        var primitive = doc.getAsJsonArray("meshes").get(0).getAsJsonObject().getAsJsonArray("primitives").get(0).getAsJsonObject();
        for (var attribute : primitive.getAsJsonObject("attributes").entrySet()) {
            var accessor = doc.getAsJsonArray("accessors").get(attribute.getValue().getAsInt()).getAsJsonObject();
            var view = doc.getAsJsonArray("bufferViews").get(accessor.get("bufferView").getAsInt()).getAsJsonObject();
            int start = view.get("byteOffset").getAsInt(), width = view.get("byteLength").getAsInt() / 3;
            System.arraycopy(bytes, start, bytes, start + width, width);
        }
        var target = primitive.getAsJsonArray("targets").get(0).getAsJsonObject();
        var accessor = doc.getAsJsonArray("accessors").get(target.get("POSITION").getAsInt()).getAsJsonObject();
        var view = doc.getAsJsonArray("bufferViews").get(accessor.get("bufferView").getAsInt()).getAsJsonObject();
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putFloat(view.get("byteOffset").getAsInt() + 12, .2f);
        buffer.addProperty("uri", "data:application/octet-stream;base64," + Base64.getEncoder().encodeToString(bytes));
        Path compacted = directory.resolve("morph-seams.gltf"); Files.writeString(compacted, doc.toString());
        var scene = UnityAvatarAssembler.loadSourceModel(compacted);
        var mesh = scene.getMeshes().get(0);
        assertEquals(3, mesh.getVertexCount(), "Different Morph deltas must prevent a vertex merge");
        assertEquals(.2f, mesh.getMorphTargets().get(0).copyPositionDeltas()[3], 1e-6f);
        Path output = directory.resolve("morph-roundtrip/model.glb");
        UnitySceneGlbWriter.write(scene, output, () -> false);
        var restored = new AssimpModelLoader().loadModel(output, ModelImportMode.DYNAMIC).getMeshes().get(0);
        assertEquals(3, restored.getVertexCount());
        assertArrayEquals(mesh.getMorphTargets().get(0).copyPositionDeltas(),
                restored.getMorphTargets().get(0).copyPositionDeltas(), 1e-6f);
    }

    @Test void jpegTexturesAreEncodedAsPngEvenWithMisleadingFilenames() throws Exception {
        var source = fixture(false);
        String node = source.getNodeNameForMesh(source.getMeshes().get(0));
        for (String name : List.of("texture.jpg", "misnamed.png")) {
            Path image = directory.resolve(name);
            assertTrue(ImageIO.write(new BufferedImage(8, 4, BufferedImage.TYPE_INT_RGB), "jpeg", image.toFile()));
            var material = new UnityMaterialAdapter.Material("sample", UnityMaterialAdapter.Family.STANDARD,
                    new UnityMaterialAdapter.Color(1, 1, 1, 1), new UnityMaterialAdapter.Color(0, 0, 0, 1), 0, 1,
                    UnityMaterialAdapter.Alpha.OPAQUE, .5f, false, Map.of("albedo", texture(image, 0, false, true)), List.of());
            var options = new UnitySceneGlbWriter.Options(Map.of(node, new UnitySceneGlbWriter.Node(node, null, true, null,
                    Map.of(0, material), Map.of())), 0);
            Path output = directory.resolve(name + "-output/model.glb");
            UnitySceneGlbWriter.write(source, output, options, () -> false);
            String uri = imageUri(document(output), 0);
            assertTrue(uri.endsWith(".png"));
            byte[] bytes = Files.readAllBytes(output.getParent().resolve(uri));
            assertArrayEquals(new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10}, java.util.Arrays.copyOf(bytes, 8));
            var restored = ImageIO.read(output.getParent().resolve(uri).toFile());
            assertEquals(8, restored.getWidth()); assertEquals(4, restored.getHeight());
        }
    }

    @Test void oversizedTexturesUseBoundedDecodeAndReportDownsampling() throws Exception {
        Path image = directory.resolve("large.png");
        assertTrue(ImageIO.write(new BufferedImage(8, 4, BufferedImage.TYPE_INT_RGB), "png", image.toFile()));
        var material = new UnityMaterialAdapter.Material("sample", UnityMaterialAdapter.Family.STANDARD,
                new UnityMaterialAdapter.Color(1, 1, 1, 1), new UnityMaterialAdapter.Color(0, 0, 0, 1), 0, 1,
                UnityMaterialAdapter.Alpha.OPAQUE, .5f, false, Map.of("albedo", texture(image, 0, false, true)), List.of());
        var source = fixture(false);
        String node = source.getNodeNameForMesh(source.getMeshes().get(0));
        var limits = new UnitySceneGlbWriter.Limits(100, 10, 1000, 1024 * 1024, 65536, 1024 * 1024, 8);
        var options = new UnitySceneGlbWriter.Options(Map.of(node, new UnitySceneGlbWriter.Node(node, null, true, null,
                Map.of(0, material), Map.of())), 0, false, limits);
        Path target = directory.resolve("bounded/model.glb");
        var result = UnitySceneGlbWriter.write(source, target, options, () -> false);
        assertTrue(result.warnings().stream().anyMatch(message -> message.startsWith("DOWNSAMPLED_TEXTURE")));
        var doc = document(target);
        var saved = ImageIO.read(target.getParent().resolve(imageUri(doc, 0)).toFile());
        assertEquals(4, saved.getWidth()); assertEquals(2, saved.getHeight());
    }

    @Test void realAssimpRoundTripPreservesGeometrySkinMorphAndUvs() throws Exception {
        var source = fixture(false); Path target = directory.resolve("output/model.glb");
        var result = UnitySceneGlbWriter.write(source, target, () -> false);
        var loaded = new AssimpModelLoader().loadModel(target, ModelImportMode.DYNAMIC);
        assertEquals(Files.size(target), result.bytes()); assertEquals(1, loaded.getMeshes().size());
        var a = source.getMeshes().get(0); var b = loaded.getMeshes().get(0);
        assertArrayEquals(a.getVertices(), b.getVertices(), 1e-6f);
        assertArrayEquals(a.getNormals(), b.getNormals(), 1e-6f);
        assertArrayEquals(a.getTexCoords(), b.getTexCoords(), 1e-6f);
        assertArrayEquals(a.getVertexColors(), b.getVertexColors(), 1e-6f);
        assertArrayEquals(a.getIndices(), b.getIndices());
        assertEquals(a.getBoneOffsets().keySet(), b.getBoneOffsets().keySet());
        for (String bone : a.getBoneOffsets().keySet()) assertTrue(a.getBoneOffsets().get(bone).equals(b.getBoneOffsets().get(bone), 1e-6f), bone);
        assertArrayEquals(a.getSkinnedData().getBoneWeights(), b.getSkinnedData().getBoneWeights(), 1e-6f);
        assertArrayEquals(a.getSkinnedData().getBoneIndices(), b.getSkinnedData().getBoneIndices());
        assertEquals(a.getMorphTargets().get(0).getName(), b.getMorphTargets().get(0).getName());
        assertArrayEquals(a.getMorphTargets().get(0).copyPositionDeltas(), b.getMorphTargets().get(0).copyPositionDeltas(), 1e-6f);
        assertArrayEquals(a.getDefaultMorphWeights(), b.getDefaultMorphWeights(), 1e-6f);
        assertTrue(loaded.getRootNode().find("head").getTransformation().equals(source.getRootNode().find("head").getTransformation(), 1e-6f));
        JsonObject doc = document(target);
        assertTrue(doc.getAsJsonArray("accessors").asList().stream().anyMatch(item -> item.getAsJsonObject().has("sparse")));
        try (var files = Files.list(target.getParent())) { assertFalse(files.anyMatch(path -> path.getFileName().toString().startsWith(".unity-"))); }
    }

    @Test void normalizationUsesMorphedSkinnedVerticesAndKeepsFeetAtZero() throws Exception {
        var source = fixture(false); var local = new Matrix4f(source.getRootNode().find("root").getTransformation()).scale(1.3f);
        var root = new UnitySceneGlbWriter.Node("root", local, true, null, Map.of(), Map.of());
        var body = new UnitySceneGlbWriter.Node("body", null, true, null, Map.of(), Map.of("Smile", .65));
        Path target = directory.resolve("normalized/model.glb");
        var result = UnitySceneGlbWriter.write(source, target, new UnitySceneGlbWriter.Options(Map.of("root", root, "body", body), 1.85), () -> false);
        var loaded = new AssimpModelLoader().loadModel(target, ModelImportMode.DYNAMIC);
        double[] bounds = bounds(loaded);
        assertEquals(0, bounds[0], 2e-6); assertEquals(1.85, bounds[1] - bounds[0], 2e-6);
        assertEquals(1.85 / result.sourceHeight(), result.uniformScale(), 1e-9);
        assertEquals(.65, loaded.getMeshes().get(0).getDefaultMorphWeights()[0], 1e-6);
        assertTrue(source.getRootNode().find("root").getTransformation().getScale(new Vector3f()).x < local.getScale(new Vector3f()).x);
    }

    @Test void inactiveGeometryIsOmittedWithoutRemovingItsHierarchyOrJoints() throws Exception {
        var source = fixture(true);
        var hidden = new UnitySceneGlbWriter.Node("hidden", null, false, null, Map.of(), Map.of());
        Path target = directory.resolve("visible/model.glb");
        UnitySceneGlbWriter.write(source, target, new UnitySceneGlbWriter.Options(Map.of("hidden", hidden), 0), () -> false);
        var loaded = new AssimpModelLoader().loadModel(target, ModelImportMode.DYNAMIC);
        assertEquals(1, loaded.getMeshes().size());
        assertNotNull(loaded.getRootNode().find("hidden")); assertEquals(0, loaded.getRootNode().find("hidden").getMeshIndices().length);
        assertNotNull(loaded.getRootNode().find("head"));
    }

    @Test void eightProvidedInfluencesAreWrittenAsTwoNormalizedJointSets() throws Exception {
        var source = fixture(false); var mesh = source.getMeshes().get(0);
        int[] indices = new int[24]; float[] weights = new float[24];
        for (int i = 0; i < indices.length; i++) { indices[i] = i % 2; weights[i] = .125f; }
        var field = AssimpMesh.class.getDeclaredField("skinnedData"); field.setAccessible(true);
        field.set(mesh, new SkinnedMeshProcessor.SkinnedMeshData(indices, weights, 3));
        Path target = directory.resolve("eight/model.glb"); UnitySceneGlbWriter.write(source, target, () -> false);
        JsonObject doc = document(target);
        var attrs = doc.getAsJsonArray("meshes").get(0).getAsJsonObject().getAsJsonArray("primitives").get(0).getAsJsonObject().getAsJsonObject("attributes");
        assertTrue(attrs.has("JOINTS_1")); assertTrue(attrs.has("WEIGHTS_1"));
        var second = doc.getAsJsonArray("accessors").get(attrs.get("WEIGHTS_1").getAsInt()).getAsJsonObject();
        assertEquals(3, second.get("count").getAsInt()); assertEquals("VEC4", second.get("type").getAsString());
    }

    @Test void materialTexturesStayExternalAndPackedChannelsAreConverted() throws Exception {
        var source = fixture(false); Path albedo = png("albedo.png", 0xff4587ab); Path packed = png("packed.png", 0x40338099);
        var color = new UnityMaterialAdapter.Color(1, 1, 1, 1);
        var textures = Map.of("albedo", texture(albedo, 0, false, true), "metallic", texture(packed, 0, false, false),
                "roughness", texture(packed, 3, true, false), "occlusion", texture(packed, 1, false, false));
        var material = new UnityMaterialAdapter.Material("Test PBR", UnityMaterialAdapter.Family.STANDARD, color,
                new UnityMaterialAdapter.Color(0, 0, 0, 1), .2f, .5f, UnityMaterialAdapter.Alpha.MASK, .4f, true, textures, List.of());
        var body = new UnitySceneGlbWriter.Node("body", null, true, null, Map.of(0, material), Map.of());
        Path target = directory.resolve("textured/model.glb"); UnitySceneGlbWriter.write(source, target, new UnitySceneGlbWriter.Options(Map.of("body", body), 0), () -> false);
        JsonObject doc = document(target); var mat = doc.getAsJsonArray("materials").get(0).getAsJsonObject();
        assertEquals("MASK", mat.get("alphaMode").getAsString()); assertEquals(.4, mat.get("alphaCutoff").getAsDouble(), 1e-6);
        int mr = mat.getAsJsonObject("pbrMetallicRoughness").getAsJsonObject("metallicRoughnessTexture").get("index").getAsInt();
        String uri = imageUri(doc, mr); assertTrue(uri.startsWith("textures/"));
        var image = ImageIO.read(target.getParent().resolve(uri).toFile());
        assertEquals(0x33, image.getRGB(0, 0) & 255); assertEquals(255 - 0x40, (image.getRGB(0, 0) >>> 8) & 255);
        String ao = imageUri(doc, mat.getAsJsonObject("occlusionTexture").get("index").getAsInt());
        assertEquals(0x80, ImageIO.read(target.getParent().resolve(ao).toFile()).getRGB(0, 0) & 255);
        assertFalse(Files.readString(target.getParent().resolve(uri), StandardCharsets.ISO_8859_1).contains(directory.toString()));
    }

    @Test void failuresAndCancellationRemoveOwnedOutputAndNeverOverwriteExistingFiles() throws Exception {
        var source = fixture(false); Path target = directory.resolve("failed/model.glb");
        var limits = new UnitySceneGlbWriter.Limits(100, 10, 100, 12, 65536, 1024, 100);
        assertThrows(IOException.class, () -> UnitySceneGlbWriter.write(source, target, new UnitySceneGlbWriter.Options(Map.of(), 0, false, limits), () -> false));
        assertFalse(Files.exists(target));
        var calls = new AtomicInteger();
        assertThrows(InterruptedIOException.class, () -> UnitySceneGlbWriter.write(source, target, () -> calls.incrementAndGet() > 30));
        assertFalse(Files.exists(target));
        try (var files = Files.list(target.getParent())) { assertEquals(0, files.count()); }
        Files.writeString(target, "User data");
        assertThrows(IOException.class, () -> UnitySceneGlbWriter.write(source, target, () -> false));
        assertEquals("User data", Files.readString(target));
    }

    private Path png(String name, int argb) throws IOException {
        var image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB); image.setRGB(0, 0, argb);
        Path path = directory.resolve(name); assertTrue(ImageIO.write(image, "png", path.toFile())); return path;
    }

    private static UnityMaterialAdapter.Texture texture(Path path, int channel, boolean invert, boolean srgb) {
        return new UnityMaterialAdapter.Texture(path, "a".repeat(32), 1, 1, 0, 0, channel, invert, srgb);
    }

    private static String imageUri(JsonObject doc, int texture) {
        int image = doc.getAsJsonArray("textures").get(texture).getAsJsonObject().get("source").getAsInt();
        return doc.getAsJsonArray("images").get(image).getAsJsonObject().get("uri").getAsString();
    }

    private JsonObject document(Path glb) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(glb)).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0x46546c67, data.getInt()); assertEquals(2, data.getInt()); assertEquals(data.capacity(), data.getInt());
        int jsonLength = data.getInt(); assertEquals(0x4e4f534a, data.getInt()); byte[] json = new byte[jsonLength]; data.get(json);
        return JsonParser.parseString(new String(json, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static double[] bounds(AssimpScene scene) {
        var snapshot = PoseSnapshot.capture(1, scene, Map.of()); double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
        for (var mesh : scene.getMeshes()) {
            var palette = snapshot.getBoneTransforms(mesh); var skin = mesh.getSkinnedData(); var weights = snapshot.getMorphWeights(mesh);
            float[] positions = mesh.getVertices().clone();
            for (int morph = 0; morph < weights.length; morph++) {
                float[] delta = mesh.getMorphTargets().get(morph).copyPositionDeltas();
                if (delta != null) for (int j = 0; j < positions.length; j++) positions[j] += delta[j] * weights[morph];
            }
            int stride = skin.getBoneIndices().length / mesh.getVertexCount();
            var point = new Vector3f(); var result = new Vector3f(); var transformed = new Vector3f();
            for (int vertex = 0; vertex < mesh.getVertexCount(); vertex++) {
                point.set(positions[vertex * 3], positions[vertex * 3 + 1], positions[vertex * 3 + 2]); result.zero();
                for (int i = 0; i < stride; i++) {
                    int index = vertex * stride + i, joint = skin.getBoneIndices()[index]; float weight = skin.getBoneWeights()[index];
                    if (joint >= 0 && weight > 0) { palette[joint].transformPosition(point, transformed); result.fma(weight, transformed); }
                }
                min = Math.min(min, result.y); max = Math.max(max, result.y);
            }
        }
        return new double[]{min, max};
    }

    private AssimpScene fixture(boolean hiddenInstance) throws Exception {
        var binary = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN); var views = new JsonArray(); var accessors = new JsonArray();
        int positions = stream(binary, views, accessors, 3, "VEC3", new float[]{.2f,0,-.2f,.7f,0,.1f,.25f,1,.3f});
        int uv = stream(binary, views, accessors, 3, "VEC2", new float[]{.1f,.2f,.8f,.1f,.1f,.9f});
        int color = stream(binary, views, accessors, 3, "VEC4", new float[]{1,.5f,.2f,1,1,1,1,1,.2f,.4f,.7f,1});
        int jointsOffset = binary.position(); for (int i = 0; i < 3; i++) { binary.putShort((short)0); binary.putShort((short)1); binary.putShort((short)0); binary.putShort((short)0); }
        int joints = accessor(views, accessors, jointsOffset, 24, 5123, 3, "VEC4");
        int weights = stream(binary, views, accessors, 3, "VEC4", new float[]{.7f,.3f,0,0,.5f,.5f,0,0,.2f,.8f,0,0});
        int ibmOffset = binary.position();
        for (var matrix : List.of(new Matrix4f().translation(0, -.5f, 0), new Matrix4f().translation(-.2f, -1, -.3f)))
            for (float value : matrix.get(new float[16])) binary.putFloat(value);
        int ibm = accessor(views, accessors, ibmOffset, 128, 5126, 2, "MAT4");
        int morph = stream(binary, views, accessors, 3, "VEC3", new float[]{0,0,0,0,0,0,0,.2f,0});
        int indexOffset = binary.position(); binary.putInt(0); binary.putInt(1); binary.putInt(2);
        int indices = accessor(views, accessors, indexOffset, 12, 5125, 3, "SCALAR");
        var document = new JsonObject(); var asset = new JsonObject(); asset.addProperty("version", "2.0"); document.add("asset", asset);
        var buffer = new JsonObject(); buffer.addProperty("byteLength", binary.position());
        buffer.addProperty("uri", "data:application/octet-stream;base64," + Base64.getEncoder().encodeToString(java.util.Arrays.copyOf(binary.array(), binary.position())));
        document.add("buffers", array(buffer)); document.add("bufferViews", views); document.add("accessors", accessors);
        var nodes = new JsonArray(); var root = new JsonObject(); root.addProperty("name", "root");
        root.add("matrix", floats(new Matrix4f().translation(.3f, .5f, -.2f).rotateY(.2f).scale(1.2f).get(new float[16])));
        root.add("children", hiddenInstance ? array(1, 3, 4) : array(1, 3)); nodes.add(root);
        var hips = new JsonObject(); hips.addProperty("name", "hips"); hips.add("translation", floats(0,.5f,0)); hips.add("children", array(2)); nodes.add(hips);
        var head = new JsonObject(); head.addProperty("name", "head"); head.add("translation", floats(.2f,.5f,.3f)); nodes.add(head);
        var body = new JsonObject(); body.addProperty("name", "body"); body.addProperty("mesh", 0); body.addProperty("skin", 0); nodes.add(body);
        if (hiddenInstance) { var hidden = body.deepCopy(); hidden.addProperty("name", "hidden"); nodes.add(hidden); }
        document.add("nodes", nodes); var scene = new JsonObject(); scene.add("nodes", array(0)); document.add("scenes", array(scene)); document.addProperty("scene", 0);
        var primitive = new JsonObject(); var attributes = new JsonObject(); attributes.addProperty("POSITION", positions); attributes.addProperty("TEXCOORD_0", uv);
        attributes.addProperty("COLOR_0", color); attributes.addProperty("JOINTS_0", joints); attributes.addProperty("WEIGHTS_0", weights);
        primitive.add("attributes", attributes); primitive.addProperty("indices", indices); var target = new JsonObject(); target.addProperty("POSITION", morph); primitive.add("targets", array(target));
        var mesh = new JsonObject(); mesh.addProperty("name", "body"); mesh.add("primitives", array(primitive)); mesh.add("weights", floats(.25f));
        var extras = new JsonObject(); extras.add("targetNames", array("Smile")); mesh.add("extras", extras); document.add("meshes", array(mesh));
        var skin = new JsonObject(); skin.add("joints", array(1, 2)); skin.addProperty("inverseBindMatrices", ibm); skin.addProperty("skeleton", 1); document.add("skins", array(skin));
        Path path = directory.resolve("fixture-" + System.nanoTime() + ".gltf"); Files.writeString(path, document.toString());
        return new AssimpModelLoader().loadModel(path, ModelImportMode.DYNAMIC);
    }

    private static int stream(ByteBuffer binary, JsonArray views, JsonArray accessors, int count, String type, float[] values) {
        int start = binary.position(); for (float value : values) binary.putFloat(value);
        return accessor(views, accessors, start, binary.position() - start, 5126, count, type);
    }
    private static int accessor(JsonArray views, JsonArray accessors, int offset, int bytes, int component, int count, String type) {
        var view = new JsonObject(); view.addProperty("buffer", 0); view.addProperty("byteOffset", offset); view.addProperty("byteLength", bytes); int viewIndex = views.size(); views.add(view);
        var accessor = new JsonObject(); accessor.addProperty("bufferView", viewIndex); accessor.addProperty("componentType", component); accessor.addProperty("count", count); accessor.addProperty("type", type);
        int index = accessors.size(); accessors.add(accessor); return index;
    }
    private static JsonArray floats(float... values) { var result = new JsonArray(); for (float value : values) result.add(value); return result; }
    private static JsonArray array(Object... values) { var result = new JsonArray(); for (Object value : values) { if (value instanceof com.google.gson.JsonElement json) result.add(json); else if (value instanceof Number number) result.add(number); else result.add(String.valueOf(value)); } return result; }
}
