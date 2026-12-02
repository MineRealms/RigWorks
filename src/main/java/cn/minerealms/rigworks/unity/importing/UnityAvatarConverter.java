package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.model.AssimpNode;
import cn.minerealms.rigworks.character.importing.AvatarImportControl;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;
import com.google.gson.JsonArray;
import org.joml.Matrix4f;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One-time source conversion; the generated package uses the ordinary RigWorks runtime. */
public final class UnityAvatarConverter {
    public static final String VERSION = "source-fbx-prefab-12";
    public record Result(Path archive, String modelSha256, int nodes, int primitives, List<String> warnings) {
        public Result { warnings = List.copyOf(warnings); }
    }
    private record Payload(UnitySceneGlbWriter.Result written, Map<String, String> humanoid,
                           String sourceHash, int primitives, List<String> warnings) {}
    private UnityAvatarConverter() {}

    public static Result convert(UnityAssetGraph graph, UnityAssetGraph.AvatarCandidate candidate, Path output,
                                  double height, AvatarImportControl control) throws IOException {
        return convert(graph, candidate, output, height, false, control);
    }

    public static Result convert(UnityAssetGraph graph, UnityAssetGraph.AvatarCandidate candidate, Path output,
                                  double height, boolean modelOnly, AvatarImportControl control) throws IOException {
        if (!Double.isFinite(height) || height < .1 || height > 10) throw new IOException("Avatar height must be 0.1..10 blocks");
        Path destination = output.toAbsolutePath().normalize();
        if (Files.exists(destination)) throw new IOException("Converted avatar output already exists: " + destination);
        Files.createDirectories(destination.getParent());
        Path staging = Files.createTempDirectory(destination.getParent(), ".unity-convert-");
        try {
            var projectionWarnings = new ArrayList<String>();
            if (modelOnly) {
                var projection = cn.minerealms.rigworks.unity.graph.UnityModelPrefabProjection.project(graph, candidate);
                graph = projection.graph(); candidate = projection.candidate(); projectionWarnings.addAll(projection.warnings());
            }
            var sourceCandidate = candidate;
            Path payload = Files.createDirectory(staging.resolve("payload"));
            var converted = writeSource(graph, candidate, payload, height, control);
            var written = converted.written();
            var warnings = new ArrayList<>(projectionWarnings); warnings.addAll(converted.warnings());
            var hash = new String[1];
            control.update(AvatarImportControl.Stage.PREPARING, 0, 0, "Calibrating Humanoid and verifying avatar package");
            UnityWorkerPackageCli.buildPrepared(payload, destination, (scene, resource, modelHash) -> {
                control.checkCancelled();
                var mapping = new LinkedHashMap<String, String>();
                converted.humanoid().forEach((role, source) -> mapping.put(role, written.nodeNames().getOrDefault(source, source)));
                var authored = UnityAvatarAuthor.author(scene, mapping, resource, modelHash, height);
                var secondary = UnitySecondaryPhysicsAuthor.author(scene, mapping);
                warnings.addAll(secondary.warnings());
                var visual = authored.visual();
                if (secondary.physics() != null) visual = new cn.minerealms.rigworks.character.core.CharacterVisualConfig(
                        visual.profile(), visual.equipment(), visual.transform(), modelHash, visual.rig(), secondary.physics(),
                        new cn.minerealms.rigworks.character.core.CharacterVisualConfig.Options(false, true, true, false));
                var provenance = authored.provenance();
                provenance.addProperty("producer", "rigworks.source-converter");
                provenance.addProperty("converterVersion", VERSION);
                provenance.addProperty("sourceGuid", sourceCandidate.guid());
                provenance.addProperty("sourceRootFileId", sourceCandidate.rootFileId());
                provenance.addProperty("sourcePath", sourceCandidate.assetPath());
                provenance.addProperty("fbxOnly", modelOnly);
                provenance.addProperty("sourceModelSha256", converted.sourceHash());
                provenance.addProperty("requiresUnityEditor", false);
                provenance.addProperty("targetHeight", height);
                provenance.addProperty("uniformScale", written.uniformScale());
                var messages = new JsonArray(); warnings.forEach(messages::add); provenance.add("sourceWarnings", messages);
                hash[0] = modelHash;
                return new UnityAvatarAuthor.Result(visual, provenance);
            }, control);
            return new Result(destination, hash[0], written.nodeNames().size(), converted.primitives(), warnings);
        } finally { UnityWorkerPackageCli.removeOwnedTree(staging); }
    }

    /** Scope ends before package verification loads a second scene; source Morph arrays can be reclaimed. */
    private static Payload writeSource(UnityAssetGraph graph, UnityAssetGraph.AvatarCandidate candidate, Path payload,
                                        double height, AvatarImportControl control) throws IOException {
        var assembled = UnityAvatarAssembler.assemble(graph, candidate, control);
        var clips = UnityMorphAnimationParser.read(graph, assembled.animationNodes(), control::isCancelled);
        control.update(AvatarImportControl.Stage.PREPARING, 0, 0, "Writing portable meshes, skinning, materials and neutral Morphs");
        var written = UnitySceneGlbWriter.write(assembled.sourceScene(), payload.resolve("model.glb"),
                new UnitySceneGlbWriter.Options(writerNodes(assembled), height, true, UnitySceneGlbWriter.Limits.defaults(), clips.clips()), control::isCancelled);
        var warnings = new ArrayList<>(assembled.avatar().warnings()); warnings.addAll(clips.warnings()); warnings.addAll(written.warnings());
        var entry = assembled.sourceModel().entry();
        String hash = entry.sha256().isBlank() ? UnityConversionCache.hash(entry.asset(), control) : entry.sha256();
        return new Payload(written, assembled.avatar().humanoid(), hash,
                assembled.avatar().nodes().stream().mapToInt(node -> node.primitives().size()).sum(), List.copyOf(warnings));
    }

    /** Added grouping transforms are folded into source locals without changing skin joint identities. */
    private static Map<String, UnitySceneGlbWriter.Node> writerNodes(UnityAvatarAssembler.Result source) throws IOException {
        double importerScale = UnityModelMetadata.read(source.sourceModel()).globalScale();
        var globals = new LinkedHashMap<String, Matrix4f>();
        var sourceNodes = new HashMap<String, UnityAvatarScene.Node>();
        var ordered = source.avatar().nodes();
        var matrices = new ArrayList<Matrix4f>();
        for (var node : ordered) {
            var matrix = node.parent() < 0 ? node.local() : new Matrix4f(matrices.get(node.parent())).mul(node.local());
            matrices.add(matrix);
            var inMeshUnits = new Matrix4f(matrix).m30((float) (matrix.m30() / importerScale))
                    .m31((float) (matrix.m31() / importerScale)).m32((float) (matrix.m32() / importerScale));
            globals.put(node.name(), inMeshUnits); sourceNodes.put(node.name(), node);
        }
        var overrides = new LinkedHashMap<String, UnitySceneGlbWriter.Node>();
        var weighted = new java.util.HashSet<String>();
        for (var node : ordered) for (var primitive : node.primitives()) {
            var mesh = primitive.mesh(); var skin = mesh.getSkinnedData();
            if (skin == null) continue;
            var palette = new ArrayList<>(mesh.getBoneOffsets().keySet());
            int[] joints = skin.getBoneIndices(); float[] weights = skin.getBoneWeights();
            for (int i = 0; i < weights.length; i++) if (weights[i] > 0) {
                if (joints[i] < 0 || joints[i] >= palette.size()) throw new IOException("Invalid imported skin joint");
                weighted.add(palette.get(joints[i]));
            }
        }
        appendSource(source.sourceScene().getRootNode(), null, globals, sourceNodes, importerScale, overrides, weighted, 0);
        return overrides;
    }

    private static void appendSource(AssimpNode node, AssimpNode parent, Map<String, Matrix4f> globals,
                                      Map<String, UnityAvatarScene.Node> sourceNodes, double importerScale,
                                      Map<String, UnitySceneGlbWriter.Node> overrides, java.util.Set<String> weighted, int depth) throws IOException {
        if (depth > 128) throw new IOException("Source FBX hierarchy exceeds 128 levels");
        var authored = sourceNodes.get(node.getName());
        var global = globals.get(node.getName());
        if (global == null || authored == null) {
            if (weighted.contains(node.getName())) throw new IOException("Selected Prefab removes a weighted skeleton node: " + node.getName());
            // Unweighted deleted source helpers remain hidden identities, never restored geometry.
            overrides.put(node.getName(), new UnitySceneGlbWriter.Node(node.getName(), null, false, List.of(), Map.of(), Map.of()));
            for (var child : node.getChildren()) appendSource(child, node, globals, sourceNodes, importerScale, overrides, weighted, depth + 1);
            return;
        }
        Matrix4f local;
        if (parent == null) local = new Matrix4f().scaling((float) importerScale).mul(global);
        else {
            var parentGlobal = globals.get(parent.getName());
            if (parentGlobal == null) throw new IOException("Source skeleton parent is missing: " + parent.getName());
            local = new Matrix4f(parentGlobal).invert().mul(global);
        }
        var primitives = new ArrayList<Integer>();
        var materials = new LinkedHashMap<Integer, UnityMaterialAdapter.Material>();
        var weights = new LinkedHashMap<String, Double>();
        for (var primitive : authored.primitives()) {
            int mesh = primitive.mesh().getIndex(); primitives.add(mesh); materials.put(mesh, primitive.material());
            for (var entry : primitive.morphWeights().entrySet()) {
                Double previous = weights.putIfAbsent(entry.getKey(), entry.getValue());
                if (previous != null && !previous.equals(entry.getValue())) throw new IOException("Conflicting Morph defaults on renderer: " + node.getName());
            }
        }
        overrides.put(node.getName(), new UnitySceneGlbWriter.Node(node.getName(), local, true, primitives, materials, weights));
        for (var child : node.getChildren()) appendSource(child, node, globals, sourceNodes, importerScale, overrides, weighted, depth + 1);
    }
}
