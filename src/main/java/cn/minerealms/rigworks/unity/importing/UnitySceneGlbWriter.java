package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.animation.MorphTarget;
import cn.minerealms.assimploader.animation.SkinnedMeshProcessor;
import cn.minerealms.assimploader.model.AssimpMesh;
import cn.minerealms.assimploader.model.AssimpNode;
import cn.minerealms.assimploader.model.AssimpScene;
import cn.minerealms.assimploader.util.CoordinateSystemConverter;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Import-time scene carrier. All input matrices and positions are already in engine Minecraft space. */
public final class UnitySceneGlbWriter {
    public record Node(String name, Matrix4f local, boolean visible, List<Integer> primitives,
                       Map<Integer, UnityMaterialAdapter.Material> materials, Map<String, Double> morphWeights) {
        public Node {
            local = local == null ? null : new Matrix4f(local);
            primitives = primitives == null ? null : List.copyOf(primitives);
            materials = materials == null ? Map.of() : Map.copyOf(materials);
            morphWeights = morphWeights == null ? Map.of() : Map.copyOf(morphWeights);
        }
        @Override public Matrix4f local() { return local == null ? null : new Matrix4f(local); }
    }

    public record Limits(int maxNodes, int maxPrimitives, int maxVertices, long maxBinBytes,
                         int maxJsonBytes, long maxTextureBytes, int maxTexturePixels) {
        public Limits {
            if (maxNodes < 1 || maxPrimitives < 1 || maxVertices < 1 || maxBinBytes < 1 || maxBinBytes > 0x7fff_0000L
                    || maxJsonBytes < 1 || maxTextureBytes < 1 || maxTexturePixels < 1)
                throw new IllegalArgumentException("Invalid Unity GLB output limits");
        }
        public static Limits defaults() { return new Limits(100_000, 20_000, 5_000_000, 1024L * 1024 * 1024, 16 * 1024 * 1024, 128L * 1024 * 1024, 32_000_000); }
    }

    /** reflectionX selects X instead of Z for the final left-handed to right-handed basis change. */
    public record Options(Map<String, Node> nodes, double targetHeight, boolean reflectionX, Limits limits,
                          List<UnityMorphAnimationParser.Clip> morphClips) {
        public Options {
            nodes = nodes == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(nodes));
            Objects.requireNonNull(limits);
            morphClips = List.copyOf(morphClips);
            if (morphClips.size() > 128) throw new IllegalArgumentException("Source Morph clip limit exceeded");
            if (!Double.isFinite(targetHeight) || targetHeight < 0 || targetHeight > 100)
                throw new IllegalArgumentException("Invalid Unity target height");
        }
        public Options(Map<String, Node> nodes, double targetHeight, boolean reflectionX, Limits limits) {
            this(nodes, targetHeight, reflectionX, limits, List.of());
        }
        public Options(Map<String, Node> nodes, double targetHeight) { this(nodes, targetHeight, true, Limits.defaults()); }
        public static Options defaults() { return new Options(Map.of(), 0, false, Limits.defaults()); }
    }

    public record Result(Path output, long bytes, double sourceHeight, double uniformScale,
                         Map<String, String> nodeNames, List<String> warnings) {
        public Result { nodeNames = Map.copyOf(nodeNames); warnings = List.copyOf(warnings); }
    }

    private UnitySceneGlbWriter() {}

    public static Result write(AssimpScene scene, Path output, Options options, BooleanSupplier cancelled) throws IOException {
        return new Writer(scene, output, options, cancelled).write();
    }

    public static Result write(AssimpScene scene, Path output, BooleanSupplier cancelled) throws IOException {
        return write(scene, output, Options.defaults(), cancelled);
    }

    private record PlacedMesh(AssimpNode node, int index, UnityMaterialAdapter.Material material, float[] weights) {}
    private static final class Writer {
        final AssimpScene scene;
        final Path output;
        final Options options;
        final BooleanSupplier cancelled;
        final Matrix4f basis;
        final JsonObject document = new JsonObject();
        final JsonArray nodes = new JsonArray(), meshes = new JsonArray(), skins = new JsonArray(), materials = new JsonArray();
        final JsonArray views = new JsonArray(), accessors = new JsonArray(), textures = new JsonArray(), images = new JsonArray();
        final Map<String, Integer> sourceIndices = new LinkedHashMap<>();
        final Map<String, String> names = new LinkedHashMap<>();
        final IdentityHashMap<AssimpNode, Matrix4f> globals = new IdentityHashMap<>();
        final IdentityHashMap<AssimpNode, Node> overrides = new IdentityHashMap<>();
        final List<AssimpNode> sourceNodes = new ArrayList<>();
        final List<PlacedMesh> placed = new ArrayList<>();
        final Map<PlacedMesh, Integer> meshNodes = new LinkedHashMap<>();
        final Map<String, Integer> textureCache = new LinkedHashMap<>();
        final Map<String, Integer> materialCache = new LinkedHashMap<>();
        final List<Path> createdTextures = new ArrayList<>();
        final Set<String> warnings = new LinkedHashSet<>();
        final Set<String> usedNames = new HashSet<>();
        final double[] minimum = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        final double[] maximum = {Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
        Binary binary;
        double scale = 1, height;

        Writer(AssimpScene scene, Path output, Options options, BooleanSupplier cancelled) {
            this.scene = Objects.requireNonNull(scene); this.output = Objects.requireNonNull(output).toAbsolutePath().normalize();
            this.options = Objects.requireNonNull(options); this.cancelled = Objects.requireNonNull(cancelled);
            basis = options.reflectionX() ? new Matrix4f().scaling(-1, 1, 1) : new Matrix4f().scaling(1, 1, -1);
        }

        Result write() throws IOException {
            check();
            if (Files.exists(output)) throw invalid("Output already exists: " + output);
            if (scene.getRootNode() == null) throw invalid("Scene has no root");
            Files.createDirectories(output.getParent());
            Path bin = Files.createTempFile(output.getParent(), ".unity-scene-", ".bin");
            Path json = null;
            boolean ownsOutput = false, success = false;
            try {
                gather(scene.getRootNode(), new Matrix4f(), true, 0, new IdentityHashMap<>());
                for (String key : options.nodes().keySet()) if (!sourceIndices.containsKey(key)) throw invalid("Unknown overridden node " + key);
                if (placed.isEmpty()) throw invalid("Selected Avatar has no active triangle geometry");
                if (!scene.getAnimations().isEmpty()) warnings.add("UNCONVERTED_SOURCE_ANIMATIONS: " + scene.getAnimations().size());
                measure();
                try (var data = new Binary(bin, options.limits().maxBinBytes(), cancelled)) {
                    binary = data;
                    for (PlacedMesh mesh : placed) writeMesh(mesh);
                    writeMorphAnimations();
                    binary.align();
                }
                var asset = new JsonObject(); asset.addProperty("version", "2.0"); asset.addProperty("generator", "RigWorks Unity source converter 1"); document.add("asset", asset);
                var buffer = new JsonObject(); buffer.addProperty("byteLength", Files.size(bin)); document.add("buffers", array(buffer));
                document.add("nodes", nodes); document.add("meshes", meshes); document.add("bufferViews", views); document.add("accessors", accessors);
                document.add("materials", materials);
                if (!skins.isEmpty()) document.add("skins", skins);
                if (!images.isEmpty()) { document.add("images", images); document.add("textures", textures); }
                if (materials.toString().contains("KHR_materials_emissive_strength")) document.add("extensionsUsed", array("KHR_materials_emissive_strength"));
                normalizeRoot();
                var activeScene = new JsonObject(); activeScene.add("nodes", array(nodes.size() - 1)); document.add("scenes", array(activeScene)); document.addProperty("scene", 0);
                json = Files.createTempFile(output.getParent(), ".unity-scene-", ".json");
                try (var stream = new LimitedOutput(Files.newOutputStream(json), options.limits().maxJsonBytes());
                     var text = new OutputStreamWriter(stream, StandardCharsets.UTF_8)) { new Gson().toJson(document, text); }
                check();
                long jsonSize = Files.size(json), binSize = Files.size(bin), jsonPadded = (jsonSize + 3) & ~3L;
                long total = 12 + 8 + jsonPadded + 8 + binSize;
                if (total > 0xffff_ffffL) throw invalid("GLB exceeds the unsigned 32-bit container size");
                Files.createFile(output); ownsOutput = true;
                try (var stream = new BufferedOutputStream(Files.newOutputStream(output, StandardOpenOption.WRITE), 64 * 1024)) {
                    integer(stream, 0x46546c67); integer(stream, 2); integer(stream, (int) total);
                    integer(stream, (int) jsonPadded); integer(stream, 0x4e4f534a); copy(json, stream);
                    for (long i = jsonSize; i < jsonPadded; i++) stream.write(0x20);
                    integer(stream, (int) binSize); integer(stream, 0x004e4942); copy(bin, stream);
                }
                check(); success = true;
                return new Result(output, total, height, scale, names, new ArrayList<>(warnings));
            } finally {
                Files.deleteIfExists(bin);
                if (json != null) Files.deleteIfExists(json);
                if (!success) {
                    if (ownsOutput) Files.deleteIfExists(output);
                    for (Path file : createdTextures) Files.deleteIfExists(file);
                }
            }
        }

        void gather(AssimpNode node, Matrix4f parent, boolean parentVisible, int depth,
                    IdentityHashMap<AssimpNode, Boolean> visited) throws IOException {
            check();
            if (depth > 128 || visited.put(node, Boolean.TRUE) != null) throw invalid("Cyclic or excessively deep scene hierarchy");
            if (sourceNodes.size() >= options.limits().maxNodes()) throw invalid("Node budget exceeded");
            String original = node.getName();
            if (original == null || original.isBlank() || sourceIndices.containsKey(original)) throw invalid("Ambiguous source node " + original);
            Node override = options.nodes().get(original);
            if (override == null) override = new Node(original, null, true, null, Map.of(), Map.of());
            String name = override.name() == null || override.name().isBlank() ? original : override.name();
            if (!usedNames.add(name)) throw invalid("Duplicate exported node " + name);
            Matrix4f local = override.local() == null ? new Matrix4f(node.getTransformation()) : override.local();
            affine(local, "node " + original);
            int index = sourceNodes.size(); sourceNodes.add(node); sourceIndices.put(original, index); names.put(original, name); overrides.put(node, override);
            var target = new JsonObject(); target.addProperty("name", name); target.add("matrix", matrix(convert(local))); nodes.add(target);
            Matrix4f global = new Matrix4f(parent).mul(local); globals.put(node, global);
            boolean visible = parentVisible && override.visible();
            if (visible) {
                List<Integer> indices = override.primitives() == null ? java.util.Arrays.stream(node.getMeshIndices()).boxed().toList() : override.primitives();
                var declared = new HashSet<Integer>(); for (int mesh : node.getMeshIndices()) declared.add(mesh);
                var unique = new HashSet<Integer>();
                for (int meshIndex : indices) {
                    if (!declared.contains(meshIndex) || !unique.add(meshIndex) || meshIndex < 0 || meshIndex >= scene.getMeshes().size())
                        throw invalid("Invalid primitive " + meshIndex + " for node " + original);
                    if (placed.size() >= options.limits().maxPrimitives()) throw invalid("Primitive budget exceeded");
                    var mesh = scene.getMeshes().get(meshIndex);
                    float[] weights = mesh.getDefaultMorphWeights();
                    for (int i = 0; i < weights.length; i++) {
                        String morph = mesh.getMorphTargets().get(i).getName();
                        Double value = override.morphWeights().get(morph);
                        if (value == null && mesh.getMorphTargetAliases().containsKey(morph)) value = override.morphWeights().get(mesh.getMorphTargetAliases().get(morph));
                        if (value != null) weights[i] = finite(value.floatValue(), "Morph " + morph);
                    }
                    placed.add(new PlacedMesh(node, meshIndex, override.materials().get(meshIndex), weights));
                }
            }
            var children = new JsonArray();
            for (AssimpNode child : node.getChildren()) { children.add(sourceNodes.size()); gather(child, global, visible, depth + 1, visited); }
            if (!children.isEmpty()) target.add("children", children);
        }

        void measure() throws IOException {
            long vertices = 0;
            for (PlacedMesh placedMesh : placed) {
                var mesh = scene.getMeshes().get(placedMesh.index());
                vertices += mesh.getVertexCount();
                if (vertices > options.limits().maxVertices()) throw invalid("Vertex budget exceeded");
                float[] positions = morphed(mesh, placedMesh.weights());
                var skin = mesh.getSkinnedData();
                Matrix4f[] palette = palette(mesh);
                int stride = stride(mesh);
                var point = new Vector3f(); var transformed = new Vector3f(); var result = new Vector3f();
                for (int vertex = 0; vertex < mesh.getVertexCount(); vertex++) {
                    if ((vertex & 1023) == 0) check();
                    point.set(positions[vertex * 3], positions[vertex * 3 + 1], positions[vertex * 3 + 2]);
                    if (skin == null) globals.get(placedMesh.node()).transformPosition(point, result);
                    else {
                        result.zero(); float total = 0;
                        for (int influence = 0; influence < stride; influence++) {
                            int slot = vertex * stride + influence; float weight = skin.getBoneWeights()[slot]; int joint = skin.getBoneIndices()[slot];
                            if (weight <= 0) continue;
                            if (!Float.isFinite(weight) || joint < 0 || joint >= palette.length) throw invalid("Invalid skin influence in " + mesh.getName());
                            palette[joint].transformPosition(point, transformed); result.fma(weight, transformed); total += weight;
                        }
                        if (total <= 1e-8f) throw invalid("Unweighted vertex in skinned primitive " + mesh.getName());
                        result.div(total);
                    }
                    for (int axis = 0; axis < 3; axis++) {
                        float value = finite(result.get(axis), "neutral vertex"); minimum[axis] = Math.min(minimum[axis], value); maximum[axis] = Math.max(maximum[axis], value);
                    }
                }
            }
            height = maximum[1] - minimum[1];
            if (!Double.isFinite(height) || height <= 1e-8) throw invalid("Avatar has no finite height");
            if (options.targetHeight() > 0) scale = options.targetHeight() / height;
        }

        float[] morphed(AssimpMesh mesh, float[] weights) throws IOException {
            float[] result = mesh.getVertices();
            for (int i = 0; i < weights.length; i++) if (Math.abs(weights[i]) > 1e-8f) {
                if (result == mesh.getVertices()) result = result.clone();
                float[] delta = mesh.getMorphTargets().get(i).copyPositionDeltas();
                if (delta == null) continue;
                if (delta.length != result.length) throw invalid("Morph stream length mismatch");
                for (int j = 0; j < delta.length; j++) result[j] += delta[j] * weights[i];
            }
            return result;
        }

        Matrix4f[] palette(AssimpMesh mesh) throws IOException {
            if (!mesh.hasBones()) return new Matrix4f[0];
            if (mesh.getBoneOffsets().size() > 65535) throw invalid("glTF skin joint limit exceeded");
            var result = new Matrix4f[mesh.getBoneOffsets().size()]; int i = 0;
            for (var bone : mesh.getBoneOffsets().entrySet()) {
                Integer index = sourceIndices.get(bone.getKey());
                if (index == null) throw invalid("Missing joint node " + bone.getKey());
                affine(bone.getValue(), "inverse bind " + bone.getKey());
                result[i++] = new Matrix4f(globals.get(sourceNodes.get(index))).mul(bone.getValue());
            }
            return result;
        }

        int stride(AssimpMesh mesh) throws IOException {
            var skin = mesh.getSkinnedData();
            if (skin == null) return 0;
            int count = mesh.getVertexCount();
            if (count == 0 || skin.getVertexCount() != count || skin.getBoneIndices().length != skin.getBoneWeights().length
                    || skin.getBoneIndices().length % count != 0) throw invalid("Invalid skin stream layout for " + mesh.getName());
            int stride = skin.getBoneIndices().length / count;
            if (stride < 1 || stride > 8) throw invalid("Unsupported skin influence count " + stride);
            return stride;
        }

        void writeMesh(PlacedMesh instance) throws IOException {
            check(); var mesh = scene.getMeshes().get(instance.index()); int count = mesh.getVertexCount();
            if (count < 1 || mesh.getIndices().length < 3 || mesh.getIndices().length % 3 != 0) throw invalid("Expected triangle primitive " + mesh.getName());
            var primitive = new JsonObject(); var attributes = new JsonObject();
            attributes.addProperty("POSITION", vectors(mesh.getVertices(), count, 3, true, true));
            if (mesh.getNormals() != null) attributes.addProperty("NORMAL", vectors(mesh.getNormals(), count, 3, true, false));
            if (mesh.getTexCoords() != null) attributes.addProperty("TEXCOORD_0", uv(mesh, instance.material()));
            if (mesh.getVertexColors() != null) attributes.addProperty("COLOR_0", vectors(mesh.getVertexColors(), count, 4, false, false));
            if (mesh.hasTangentsAndBitangents() && mesh.hasNormals()) attributes.addProperty("TANGENT", tangents(mesh));
            int influences = stride(mesh);
            if (influences > 0) {
                attributes.addProperty("JOINTS_0", joints(mesh, 0)); attributes.addProperty("WEIGHTS_0", weights(mesh, 0));
                if (influences > 4) { attributes.addProperty("JOINTS_1", joints(mesh, 4)); attributes.addProperty("WEIGHTS_1", weights(mesh, 4)); }
            }
            primitive.add("attributes", attributes); primitive.addProperty("indices", indices(mesh)); primitive.addProperty("mode", 4);
            primitive.addProperty("material", material(instance.material(), mesh.getMaterialIndex()));
            var targetNames = new JsonArray(); var targets = new JsonArray();
            for (MorphTarget morph : mesh.getMorphTargets()) {
                var target = new JsonObject(); float[] positions = morph.copyPositionDeltas(), normals = morph.copyNormalDeltas();
                if (positions != null || normals == null) target.addProperty("POSITION", sparse(positions, count, true));
                if (normals != null) target.addProperty("NORMAL", sparse(normals, count, false));
                targets.add(target); targetNames.add(morph.getName());
            }
            if (!targets.isEmpty()) primitive.add("targets", targets);
            var outputMesh = new JsonObject(); outputMesh.addProperty("name", mesh.getName()); outputMesh.add("primitives", array(primitive));
            if (!targetNames.isEmpty()) {
                var extras = new JsonObject(); extras.add("targetNames", targetNames); outputMesh.add("extras", extras); outputMesh.add("weights", floats(instance.weights()));
            }
            int meshIndex = meshes.size(); meshes.add(outputMesh);
            int parentIndex = sourceIndices.get(instance.node().getName()); JsonObject node = nodes.get(parentIndex).getAsJsonObject();
            int outputNode = parentIndex;
            if (node.has("mesh")) {
                if (nodes.size() >= options.limits().maxNodes()) throw invalid("Output node budget exceeded");
                node = new JsonObject(); String name = unique("__rw_primitive_" + instance.index()); node.addProperty("name", name);
                JsonArray children = nodes.get(parentIndex).getAsJsonObject().getAsJsonArray("children");
                if (children == null) { children = new JsonArray(); nodes.get(parentIndex).getAsJsonObject().add("children", children); }
                children.add(nodes.size()); outputNode = nodes.size(); nodes.add(node);
            }
            meshNodes.put(instance, outputNode);
            node.addProperty("mesh", meshIndex);
            if (influences > 0) {
                var skin = new JsonObject(); var joints = new JsonArray();
                long start = binary.position();
                for (var bone : mesh.getBoneOffsets().entrySet()) {
                    joints.add(sourceIndices.get(bone.getKey()));
                    for (float value : convert(bone.getValue()).get(new float[16])) binary.floating(value);
                }
                skin.add("joints", joints); skin.addProperty("skeleton", 0);
                skin.addProperty("inverseBindMatrices", accessor(view(start, 0), 5126, mesh.getBoneOffsets().size(), "MAT4", null, null));
                node.addProperty("skin", skins.size()); skins.add(skin);
            }
        }

        void writeMorphAnimations() throws IOException {
            var animations = new JsonArray(); long remaining = 4_000_000;
            for (var clip : options.morphClips()) {
                check();
                if (!Double.isFinite(clip.duration()) || clip.duration() < 0 || clip.duration() > 120)
                    throw invalid("Invalid source animation duration: " + clip.name());
                int frames = Math.max(1, (int) Math.ceil(clip.duration() * 30) + 1);
                var bound = new LinkedHashMap<PlacedMesh, Map<Integer, UnityMorphAnimationParser.Curve>>();
                long required = 0;
                for (var instance : placed) {
                    var mesh = scene.getMeshes().get(instance.index());
                    var curves = new LinkedHashMap<Integer, UnityMorphAnimationParser.Curve>();
                    for (var curve : clip.curves()) if (curve.node().equals(instance.node().getName())) {
                        for (int target = 0; target < mesh.getMorphTargets().size(); target++) {
                            String name = mesh.getMorphTargets().get(target).getName();
                            if (curve.morph().equals(name) || curve.morph().equals(mesh.getMorphTargetAliases().get(name)))
                                curves.put(target, curve);
                        }
                    }
                    if (!curves.isEmpty()) { bound.put(instance, curves); required += (long) frames * mesh.getMorphTargets().size(); }
                }
                if (bound.isEmpty()) { warnings.add("UNBOUND_MORPH_CLIP: " + clip.name()); continue; }
                if (required > remaining) { warnings.add("ANIMATION_OUTPUT_BUDGET: skipped " + clip.name()); continue; }
                remaining -= required;
                long start = binary.position();
                for (int frame = 0; frame < frames; frame++) binary.floating((float) (frames == 1 ? 0 : clip.duration() * frame / (frames - 1)));
                int times = accessor(view(start, 0), 5126, frames, "SCALAR", new float[]{0}, new float[]{(float) clip.duration()});
                var channels = new JsonArray(); var samplers = new JsonArray();
                for (var binding : bound.entrySet()) {
                    check(); var instance = binding.getKey(); start = binary.position();
                    for (int frame = 0; frame < frames; frame++) {
                        double time = frames == 1 ? 0 : clip.duration() * frame / (frames - 1);
                        for (int morph = 0; morph < instance.weights().length; morph++) {
                            var curve = binding.getValue().get(morph);
                            binary.floating(finite(curve == null ? instance.weights()[morph] : curve.sample(time), "animation " + clip.name()));
                        }
                    }
                    int weights = accessor(view(start, 0), 5126, frames * instance.weights().length, "SCALAR", null, null);
                    var sampler = new JsonObject(); sampler.addProperty("input", times); sampler.addProperty("output", weights); sampler.addProperty("interpolation", "LINEAR");
                    var target = new JsonObject(); target.addProperty("node", meshNodes.get(instance)); target.addProperty("path", "weights");
                    var channel = new JsonObject(); channel.addProperty("sampler", samplers.size()); channel.add("target", target);
                    samplers.add(sampler); channels.add(channel);
                }
                var animation = new JsonObject(); animation.addProperty("name", clip.name()); animation.add("channels", channels); animation.add("samplers", samplers);
                animations.add(animation);
            }
            if (!animations.isEmpty()) document.add("animations", animations);
        }

        int vectors(float[] values, int count, int width, boolean reflection, boolean bounds) throws IOException {
            if (values.length != count * width) throw invalid("Geometry stream length mismatch");
            long start = binary.position(); float[] min = new float[width], max = new float[width];
            java.util.Arrays.fill(min, Float.POSITIVE_INFINITY); java.util.Arrays.fill(max, Float.NEGATIVE_INFINITY);
            for (int i = 0; i < count; i++) {
                if ((i & 1023) == 0) check();
                for (int axis = 0; axis < width; axis++) {
                    float value = values[i * width + axis]; if (reflection && axis == (options.reflectionX() ? 0 : 2)) value = -value;
                    binary.floating(value); min[axis] = Math.min(min[axis], value); max[axis] = Math.max(max[axis], value);
                }
            }
            return accessor(view(start, 34962), 5126, count, "VEC" + width, bounds ? min : null, bounds ? max : null);
        }

        int uv(AssimpMesh mesh, UnityMaterialAdapter.Material material) throws IOException {
            float[] uv = mesh.getTexCoords(); var texture = uvReference(material);
            if (texture == null || texture.scaleX() == 1 && texture.scaleY() == 1 && texture.offsetX() == 0 && texture.offsetY() == 0)
                return vectors(uv, mesh.getVertexCount(), 2, false, false);
            long start = binary.position();
            for (int i = 0; i < mesh.getVertexCount(); i++) { binary.floating(uv[i * 2] * texture.scaleX() + texture.offsetX()); binary.floating(uv[i * 2 + 1] * texture.scaleY() + texture.offsetY()); }
            return accessor(view(start, 34962), 5126, mesh.getVertexCount(), "VEC2", null, null);
        }

        int tangents(AssimpMesh mesh) throws IOException {
            long start = binary.position(); var t = new Vector3f(); var b = new Vector3f(); var n = new Vector3f();
            Matrix4f input = CoordinateSystemConverter.getConversionMatrix(mesh.getSourceCoordinateSystem());
            for (int i = 0; i < mesh.getVertexCount(); i++) {
                t.set(mesh.getTangents()[i * 3], mesh.getTangents()[i * 3 + 1], mesh.getTangents()[i * 3 + 2]);
                b.set(mesh.getBitangents()[i * 3], mesh.getBitangents()[i * 3 + 1], mesh.getBitangents()[i * 3 + 2]);
                n.set(mesh.getNormals()[i * 3], mesh.getNormals()[i * 3 + 1], mesh.getNormals()[i * 3 + 2]);
                input.transformDirection(t); input.transformDirection(b); basis.transformDirection(t); basis.transformDirection(b); basis.transformDirection(n);
                t.normalize(); binary.floating(t.x); binary.floating(t.y); binary.floating(t.z); binary.floating(n.cross(t).dot(b) < 0 ? -1 : 1);
            }
            return accessor(view(start, 34962), 5126, mesh.getVertexCount(), "VEC4", null, null);
        }

        int joints(AssimpMesh mesh, int first) throws IOException {
            long start = binary.position(); int stride = stride(mesh); var skin = mesh.getSkinnedData();
            for (int vertex = 0; vertex < mesh.getVertexCount(); vertex++) for (int i = 0; i < 4; i++) {
                int joint = first + i < stride ? skin.getBoneIndices()[vertex * stride + first + i] : -1;
                float weight = first + i < stride ? skin.getBoneWeights()[vertex * stride + first + i] : 0;
                if (joint < 0 && weight > 0 || joint >= mesh.getBoneOffsets().size()) throw invalid("Skin joint index is out of range");
                binary.shortInteger(joint < 0 ? 0 : joint);
            }
            return accessor(view(start, 34962), 5123, mesh.getVertexCount(), "VEC4", null, null);
        }

        int weights(AssimpMesh mesh, int first) throws IOException {
            long start = binary.position(); int stride = stride(mesh); var skin = mesh.getSkinnedData();
            for (int vertex = 0; vertex < mesh.getVertexCount(); vertex++) {
                float total = 0; for (int i = 0; i < stride; i++) total += Math.max(0, skin.getBoneWeights()[vertex * stride + i]);
                if (!Float.isFinite(total) || total <= 1e-8) throw invalid("Invalid skin weight total");
                for (int i = 0; i < 4; i++) binary.floating(first + i < stride ? Math.max(0, skin.getBoneWeights()[vertex * stride + first + i]) / total : 0);
            }
            return accessor(view(start, 34962), 5126, mesh.getVertexCount(), "VEC4", null, null);
        }

        int indices(AssimpMesh mesh) throws IOException {
            long start = binary.position();
            // AssimpMesh retains source right-handed winding while reflecting coordinates into engine space.
            for (int value : mesh.getIndices()) {
                if (value < 0 || value >= mesh.getVertexCount()) throw invalid("Triangle index out of range");
                binary.integer(value);
            }
            return accessor(view(start, 34963), 5125, mesh.getIndices().length, "SCALAR", null, null);
        }

        int sparse(float[] values, int count, boolean bounds) throws IOException {
            if (values != null && values.length != count * 3) throw invalid("Morph stream length mismatch");
            int changed = 0; float[] min = new float[3], max = new float[3];
            java.util.Arrays.fill(min, Float.POSITIVE_INFINITY); java.util.Arrays.fill(max, Float.NEGATIVE_INFINITY);
            for (int vertex = 0; vertex < count; vertex++) {
                if (changed(values, vertex)) changed++;
                for (int axis = 0; axis < 3; axis++) {
                    float value = values == null ? 0 : finite(values[vertex * 3 + axis], "Morph delta");
                    if (axis == (options.reflectionX() ? 0 : 2)) value = -value;
                    min[axis] = Math.min(min[axis], value); max[axis] = Math.max(max[axis], value);
                }
            }
            int sparseCount = Math.max(1, changed); long start = binary.position();
            if (changed == 0) binary.integer(0);
            else for (int vertex = 0; vertex < count; vertex++) if (changed(values, vertex)) binary.integer(vertex);
            int indices = view(start, 0); start = binary.position();
            if (changed == 0) { binary.floating(0); binary.floating(0); binary.floating(0); }
            else for (int vertex = 0; vertex < count; vertex++) if (changed(values, vertex)) for (int axis = 0; axis < 3; axis++) {
                float value = values[vertex * 3 + axis]; if (axis == (options.reflectionX() ? 0 : 2)) value = -value;
                binary.floating(value);
            }
            int data = view(start, 0); var accessor = new JsonObject(); accessor.addProperty("componentType", 5126); accessor.addProperty("count", count); accessor.addProperty("type", "VEC3");
            if (bounds) { accessor.add("min", floats(min)); accessor.add("max", floats(max)); }
            var sparse = new JsonObject(); sparse.addProperty("count", sparseCount); var index = new JsonObject(); index.addProperty("bufferView", indices); index.addProperty("componentType", 5125);
            var value = new JsonObject(); value.addProperty("bufferView", data); sparse.add("indices", index); sparse.add("values", value); accessor.add("sparse", sparse);
            int result = accessors.size(); accessors.add(accessor); return result;
        }

        boolean changed(float[] values, int vertex) throws IOException {
            if ((vertex & 1023) == 0) check();
            if (values == null) return false;
            int index = vertex * 3;
            return finite(values[index], "Morph delta") != 0 || finite(values[index + 1], "Morph delta") != 0 || finite(values[index + 2], "Morph delta") != 0;
        }

        int view(long start, int target) throws IOException {
            long length = binary.position() - start; if (length <= 0) throw invalid("Empty binary view");
            var view = new JsonObject(); view.addProperty("buffer", 0); view.addProperty("byteOffset", start); view.addProperty("byteLength", length);
            if (target != 0) view.addProperty("target", target); int index = views.size(); views.add(view); binary.align(); return index;
        }

        int accessor(int view, int component, int count, String type, float[] minimum, float[] maximum) {
            var accessor = new JsonObject(); accessor.addProperty("bufferView", view); accessor.addProperty("componentType", component); accessor.addProperty("count", count); accessor.addProperty("type", type);
            if (minimum != null) accessor.add("min", floats(minimum)); if (maximum != null) accessor.add("max", floats(maximum));
            int index = accessors.size(); accessors.add(accessor); return index;
        }

        void normalizeRoot() throws IOException {
            if (nodes.size() >= options.limits().maxNodes()) throw invalid("Output node budget exceeded");
            var normalization = new Matrix4f();
            if (options.targetHeight() > 0) {
                var translation = globals.get(scene.getRootNode()).getTranslation(new Vector3f());
                normalization.translation((float) (-translation.x * scale), (float) (-minimum[1] * scale), (float) (-translation.z * scale)).scale((float) scale);
            }
            var root = new JsonObject(); root.addProperty("name", unique("__RigWorksNormalization")); root.add("matrix", matrix(convert(normalization))); root.add("children", array(0)); nodes.add(root);
        }

        int material(UnityMaterialAdapter.Material material, int originalIndex) throws IOException {
            if (material == null) {
                if (originalIndex < 0 || originalIndex >= scene.getMaterials().size()) throw invalid("Missing material " + originalIndex);
                var source = scene.getMaterials().get(originalIndex); float[] color = source.getDiffuseColor(); var pbr = source.getPbrInputs();
                material = new UnityMaterialAdapter.Material(source.getName(), UnityMaterialAdapter.Family.UNKNOWN,
                        new UnityMaterialAdapter.Color(color[0], color[1], color[2], color[3]),
                        new UnityMaterialAdapter.Color(pbr.emissiveR(), pbr.emissiveG(), pbr.emissiveB(), 1), pbr.metallicFactor(), pbr.roughnessFactor(),
                        source.isTransparent() ? UnityMaterialAdapter.Alpha.BLEND : UnityMaterialAdapter.Alpha.OPAQUE, .5f, source.isDoubleSided(), Map.of(), List.of());
                if (source.hasTexture()) warnings.add("UNMAPPED_SOURCE_TEXTURE: " + source.getName() + "; provide its Unity material override");
            }
            warnings.addAll(material.warnings());
            var target = new JsonObject(); target.addProperty("name", material.name()); var pbr = new JsonObject(); var color = material.baseColor();
            pbr.add("baseColorFactor", floats(color.r(), color.g(), color.b(), color.a()));
            boolean packed = material.textures().containsKey("roughness") || material.textures().containsKey("metallic");
            pbr.addProperty("metallicFactor", material.textures().containsKey("metallic") ? 1 : material.metallic());
            pbr.addProperty("roughnessFactor", material.textures().containsKey("roughness") ? 1 : material.roughness());
            putTexture(pbr, "baseColorTexture", material.textures().get("albedo"), "raw");
            if (packed) pbr.add("metallicRoughnessTexture", textureInfo(packed(material.textures().get("metallic"), material.textures().get("roughness"))));
            target.add("pbrMetallicRoughness", pbr);
            putTexture(target, "normalTexture", material.textures().get("normal"), "raw");
            putTexture(target, "occlusionTexture", material.textures().get("occlusion"), "channel");
            putTexture(target, "emissiveTexture", material.textures().get("emissive"), "raw");
            var emission = material.emission(); float strength = Math.max(1, Math.max(emission.r(), Math.max(emission.g(), emission.b())));
            target.add("emissiveFactor", floats(emission.r() / strength, emission.g() / strength, emission.b() / strength));
            if (strength > 1) { var extension = new JsonObject(); var input = new JsonObject(); input.addProperty("emissiveStrength", strength); extension.add("KHR_materials_emissive_strength", input); target.add("extensions", extension); }
            target.addProperty("alphaMode", material.alpha().name()); if (material.alpha() == UnityMaterialAdapter.Alpha.MASK) target.addProperty("alphaCutoff", material.cutoff());
            target.addProperty("doubleSided", material.doubleSided());
            for (var entry : material.textures().entrySet()) {
                var reference = uvReference(material); var other = entry.getValue();
                if (reference != null && (reference.scaleX() != other.scaleX() || reference.scaleY() != other.scaleY() || reference.offsetX() != other.offsetX() || reference.offsetY() != other.offsetY()))
                    warnings.add("UNSUPPORTED_UV_TRANSFORM: " + material.name() + " " + entry.getKey() + "; albedo UV transform used");
            }
            String canonical = target.toString();
            Integer existing = materialCache.get(canonical); if (existing != null) return existing;
            int index = materials.size(); materials.add(target); materialCache.put(canonical, index); return index;
        }

        UnityMaterialAdapter.Texture uvReference(UnityMaterialAdapter.Material material) {
            if (material == null || material.textures().isEmpty()) return null;
            return material.textures().containsKey("albedo") ? material.textures().get("albedo") : material.textures().values().iterator().next();
        }

        void putTexture(JsonObject material, String slot, UnityMaterialAdapter.Texture texture, String mode) throws IOException {
            if (texture != null) material.add(slot, textureInfo(texture(texture, mode)));
        }

        JsonObject textureInfo(int texture) { var info = new JsonObject(); info.addProperty("index", texture); return info; }

        int texture(UnityMaterialAdapter.Texture texture, String mode) throws IOException {
            String key = texture.path().toAbsolutePath().normalize() + ":" + mode + ":" + texture.channel() + ":" + texture.invert() + ":" + texture.gain() + ":" + texture.bias();
            Integer cached = textureCache.get(key); if (cached != null) return cached;
            checkTexture(texture.path());
            // Minecraft's NativeImage requires PNG, including when a source filename is misleading.
            boolean direct = mode.equals("raw") && portablePng(texture.path());
            Path staged = Files.createTempFile(output.getParent(), ".unity-image-", ".png");
            try {
                if (direct) {
                    try (var destination = Files.newOutputStream(staged)) { copy(texture.path(), destination); }
                } else {
                    BufferedImage source = image(texture.path()); BufferedImage image = source;
                    if (mode.equals("channel")) {
                        image = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
                        for (int y = 0; y < image.getHeight(); y++) { check(); for (int x = 0; x < image.getWidth(); x++) { int value = channel(source.getRGB(x, y), texture); image.setRGB(x, y, value * 0x010101); } }
                    }
                    if (!ImageIO.write(image, "png", staged.toFile())) throw invalid("No PNG encoder");
                }
                int index = publishImage(staged, ".png"); textureCache.put(key, index); return index;
            } finally { Files.deleteIfExists(staged); }
        }

        int packed(UnityMaterialAdapter.Texture metallic, UnityMaterialAdapter.Texture roughness) throws IOException {
            String key = "packed:" + metallic + ":" + roughness; Integer cached = textureCache.get(key); if (cached != null) return cached;
            BufferedImage metal = metallic == null ? null : image(metallic.path());
            BufferedImage rough = roughness == null ? null : metallic != null && metallic.path().equals(roughness.path()) ? metal : image(roughness.path());
            BufferedImage source = metal != null ? metal : rough;
            if (metal != null && rough != null && (metal.getWidth() != rough.getWidth() || metal.getHeight() != rough.getHeight()))
                throw invalid("Packed metallic/roughness images have different dimensions");
            var image = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < image.getHeight(); y++) { check(); for (int x = 0; x < image.getWidth(); x++) {
                int m = metal == null ? 255 : channel(metal.getRGB(x, y), metallic), r = rough == null ? 255 : channel(rough.getRGB(x, y), roughness);
                image.setRGB(x, y, (r << 8) | m);
            } }
            Path staged = Files.createTempFile(output.getParent(), ".unity-packed-", ".png");
            try {
                if (!ImageIO.write(image, "png", staged.toFile())) throw invalid("No PNG encoder");
                int index = publishImage(staged, ".png"); textureCache.put(key, index); return index;
            } finally { Files.deleteIfExists(staged); }
        }

        BufferedImage image(Path source) throws IOException {
            checkTexture(source);
            try (var stream = ImageIO.createImageInputStream(source.toFile())) {
                if (stream == null) throw invalid("Cannot read texture " + source);
                var readers = ImageIO.getImageReaders(stream);
                if (!readers.hasNext()) throw invalid("Unsupported texture encoding " + source.getFileName());
                var reader = readers.next();
                try {
                    reader.setInput(stream, true, true);
                    int width = reader.getWidth(0), height = reader.getHeight(0); validateDimensions(width, height, source);
                    int sample = Math.max(1, Math.max((width + 4095) / 4096, (height + 4095) / 4096));
                    while ((long) ((width + sample - 1) / sample) * ((height + sample - 1) / sample) > options.limits().maxTexturePixels()) sample++;
                    var parameters = reader.getDefaultReadParam(); parameters.setSourceSubsampling(sample, sample, 0, 0);
                    if (sample > 1) warnings.add("DOWNSAMPLED_TEXTURE: " + source.getFileName() + " " + width + "x" + height
                            + " -> " + ((width + sample - 1) / sample) + "x" + ((height + sample - 1) / sample));
                    return reader.read(0, parameters);
                } finally { reader.dispose(); }
            }
        }

        boolean portablePng(Path source) throws IOException {
            try (var stream = ImageIO.createImageInputStream(source.toFile())) {
                if (stream == null) throw invalid("Cannot inspect texture " + source);
                var readers = ImageIO.getImageReaders(stream);
                if (!readers.hasNext()) throw invalid("Unsupported texture encoding " + source.getFileName());
                var reader = readers.next();
                try {
                    reader.setInput(stream, true, true); int width = reader.getWidth(0), height = reader.getHeight(0);
                    validateDimensions(width, height, source);
                    return reader.getFormatName().equalsIgnoreCase("png") && width <= 4096 && height <= 4096
                            && (long) width * height <= options.limits().maxTexturePixels();
                } finally { reader.dispose(); }
            }
        }

        void validateDimensions(int width, int height, Path source) throws IOException {
            if (width < 1 || height < 1 || width > 65536 || height > 65536 || (long) width * height > 1_000_000_000L)
                throw invalid("Source texture dimensions exceed the supported limit: " + source.getFileName());
        }

        void checkTexture(Path path) throws IOException {
            check(); if (!Files.isRegularFile(path) || Files.size(path) > options.limits().maxTextureBytes()) throw invalid("Texture file budget/missing texture: " + path);
        }

        int publishImage(Path staged, String suffix) throws IOException {
            checkTexture(staged); String hash = hash(staged); Path folder = output.getParent().resolve("textures"); Files.createDirectories(folder);
            Path target = folder.resolve(hash + suffix);
            if (Files.exists(target)) { if (!hash(target).equals(hash)) throw invalid("Texture content-hash collision"); }
            else { Files.move(staged, target); createdTextures.add(target); }
            var image = new JsonObject(); image.addProperty("uri", "textures/" + target.getFileName()); int imageIndex = images.size(); images.add(image);
            var texture = new JsonObject(); texture.addProperty("source", imageIndex); int index = textures.size(); textures.add(texture); return index;
        }

        String hash(Path path) throws IOException {
            MessageDigest digest; try { digest = MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
            try (var stream = Files.newInputStream(path)) { byte[] buffer = new byte[64 * 1024]; int count; while ((count = stream.read(buffer)) != -1) { check(); digest.update(buffer, 0, count); } }
            return HexFormat.of().formatHex(digest.digest());
        }

        int channel(int rgba, UnityMaterialAdapter.Texture texture) {
            int value = (rgba >>> switch (texture.channel()) { case 0 -> 16; case 1 -> 8; case 2 -> 0; case 3 -> 24;
                default -> throw new IllegalArgumentException("Invalid texture channel"); }) & 255;
            if (texture.invert()) value = 255 - value;
            return Math.max(0, Math.min(255, Math.round(value * texture.gain() + 255 * texture.bias())));
        }
        Matrix4f convert(Matrix4f matrix) { return new Matrix4f(basis).mul(matrix).mul(basis); }
        String unique(String prefix) { String name = prefix; for (int i = 1; !usedNames.add(name); i++) name = prefix + "_" + i; return name; }
        void check() throws IOException { if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Unity scene export cancelled"); }
        void copy(Path path, OutputStream stream) throws IOException { try (var source = Files.newInputStream(path)) { byte[] buffer = new byte[64 * 1024]; int count; while ((count = source.read(buffer)) != -1) { check(); stream.write(buffer, 0, count); } } }
    }

    private static final class Binary implements AutoCloseable {
        final OutputStream stream;
        final ByteBuffer buffer = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
        final long limit;
        final BooleanSupplier cancelled;
        long length;
        Binary(Path path, long limit, BooleanSupplier cancelled) throws IOException { stream = Files.newOutputStream(path); this.limit = limit; this.cancelled = cancelled; }
        long position() { return length; }
        void reserve(int bytes) throws IOException {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Unity binary export cancelled");
            if (length + bytes > limit) throw invalid("Binary output budget exceeded");
            if (buffer.remaining() < bytes) flush(); length += bytes;
        }
        void floating(float value) throws IOException { reserve(4); buffer.putFloat(finite(value, "binary float")); }
        void integer(int value) throws IOException { reserve(4); buffer.putInt(value); }
        void shortInteger(int value) throws IOException { reserve(2); buffer.putShort((short) value); }
        void align() throws IOException { while ((length & 3) != 0) { reserve(1); buffer.put((byte) 0); } }
        void flush() throws IOException { stream.write(buffer.array(), 0, buffer.position()); buffer.clear(); }
        @Override public void close() throws IOException { try { flush(); } finally { stream.close(); } }
    }

    private static final class LimitedOutput extends OutputStream {
        final OutputStream stream; final long limit; long length;
        LimitedOutput(OutputStream stream, long limit) { this.stream = stream; this.limit = limit; }
        @Override public void write(int value) throws IOException { if (++length > limit) throw invalid("JSON output budget exceeded"); stream.write(value); }
        @Override public void write(byte[] buffer, int offset, int count) throws IOException { if ((length += count) > limit) throw invalid("JSON output budget exceeded"); stream.write(buffer, offset, count); }
        @Override public void close() throws IOException { stream.close(); }
    }

    private static void affine(Matrix4f matrix, String context) throws IOException {
        if (!matrix.isFinite() || Math.abs(matrix.determinant()) < 1e-12 || Math.abs(matrix.m03()) > 1e-5 || Math.abs(matrix.m13()) > 1e-5
                || Math.abs(matrix.m23()) > 1e-5 || Math.abs(matrix.m33() - 1) > 1e-5) throw invalid("Invalid affine " + context);
    }
    private static float finite(float value, String context) throws IOException { if (!Float.isFinite(value)) throw invalid("Non-finite " + context); return value; }
    private static JsonArray matrix(Matrix4f matrix) { return floats(matrix.get(new float[16])); }
    private static JsonArray floats(float... values) { var array = new JsonArray(); for (float value : values) array.add(value); return array; }
    private static JsonArray array(Object... values) { var array = new JsonArray(); for (Object value : values) { if (value instanceof com.google.gson.JsonElement json) array.add(json); else if (value instanceof Number number) array.add(number); else array.add(String.valueOf(value)); } return array; }
    private static void integer(OutputStream stream, int value) throws IOException { stream.write(value); stream.write(value >>> 8); stream.write(value >>> 16); stream.write(value >>> 24); }
    private static IOException invalid(String message) { return new IOException("Unity scene export: " + message); }
}
