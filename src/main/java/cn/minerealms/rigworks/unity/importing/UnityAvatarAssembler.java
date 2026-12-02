package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.assimploader.core.AssimpModelLoader;
import cn.minerealms.assimploader.core.ModelImportMode;
import cn.minerealms.assimploader.model.AssimpScene;
import cn.minerealms.rigworks.character.importing.AvatarImportControl;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;
import cn.minerealms.rigworks.unity.graph.UnityPrefabResolver;
import cn.minerealms.rigworks.unity.graph.UnityPrefabResolver.EffectiveObject;
import cn.minerealms.rigworks.unity.graph.UnityPrefabResolver.ObjectId;
import cn.minerealms.rigworks.unity.graph.UnityPrefabResolver.Reference;
import cn.minerealms.rigworks.unity.model.FbxModelMetadata;
import cn.minerealms.rigworks.unity.model.UnityImportedModel;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolves serialized source data into ordinary geometry, skinning and neutral material inputs. */
public final class UnityAvatarAssembler {
    public record Result(UnityAvatarScene avatar, AssimpScene sourceScene,
                         UnityAssetGraph.Asset sourceModel, UnityPrefabResolver.Result prefab, Map<String, String> animationNodes) {
        public Result { animationNodes = Map.copyOf(animationNodes); }
    }
    private record Model(AssimpScene scene, UnityImportedModel.Result imported) {}

    private UnityAvatarAssembler() {}

    public static Result assemble(UnityAssetGraph graph, UnityAssetGraph.AvatarCandidate candidate,
                                  AvatarImportControl control) throws IOException {
        control.update(AvatarImportControl.Stage.PREPARING, 0, 0, "Resolving avatar Prefab and imported FBX objects");
        var models = new LinkedHashMap<String, Model>();
        var resolved = UnityPrefabResolver.resolve(graph, candidate.guid(), candidate.rootFileId(), (asset, cancelled) -> {
            control.checkCancelled();
            Model cached = models.get(asset.entry().guid());
            if (cached == null) {
                if (!asset.entry().assetPath().toLowerCase(java.util.Locale.ROOT).endsWith(".fbx"))
                    throw new IOException("Avatar source model must be FBX: " + asset.entry().assetPath());
                if (models.size() >= 8) throw new IOException("Avatar exceeds the 8 source-model conversion limit");
                var scene = loadSourceModel(asset.entry().asset());
                cached = new Model(scene, UnityImportedModel.build(asset, scene,
                        FbxModelMetadata.read(asset.entry().asset(), cancelled), cancelled));
                models.put(asset.entry().guid(), cached);
            }
            return cached.imported().objects();
        }, control::isCancelled);
        return evaluate(graph, resolved, models, control);
    }

    static AssimpScene loadSourceModel(java.nio.file.Path source) throws IOException {
        // Assimp's vertex joining ignores distinct Morph streams on otherwise identical vertices.
        return new AssimpModelLoader().loadModel(source, ModelImportMode.DYNAMIC);
    }

    private static Result evaluate(UnityAssetGraph graph, UnityPrefabResolver.Result prefab,
                                    Map<String, Model> models, AvatarImportControl control) throws IOException {
        var renderers = prefab.objects().values().stream().filter(o -> o.classId() == 137 || o.classId() == 23).toList();
        if (renderers.isEmpty()) throw new IOException("Selected Prefab contains no supported mesh renderers");
        var used = new HashSet<String>();
        for (var renderer : renderers) {
            if (!models.containsKey(renderer.source().guid()))
                throw new IOException("Renderer added outside an imported FBX needs mesh-reference conversion: " + renderer.id());
            used.add(renderer.source().guid());
        }
        if (used.size() != 1) throw new IOException("This converter currently requires one FBX skeleton; found " + used.size());
        String modelGuid = used.iterator().next();
        Model model = models.get(modelGuid);
        var sourceAsset = graph.entries().get(modelGuid);
        var metadata = UnityModelMetadata.read(sourceAsset);
        if (!metadata.useFileScale() || metadata.bakeAxisConversion())
            throw new IOException("ModelImporter useFileScale=0 or bakeAxisConversion=1 requires an additional importer adapter");
        var roleBindings = metadata.humanoid(model.scene(), Map.of());
        var transforms = new LinkedHashMap<ObjectId, EffectiveObject>();
        var goTransforms = new HashMap<ObjectId, ObjectId>();
        for (var object : prefab.objects().values()) if (object.classId() == 4 || object.classId() == 224) {
            transforms.put(object.id(), object);
            Reference go = reference(object.fields().get("m_GameObject"), "Transform.m_GameObject");
            if (go.target() == null || goTransforms.putIfAbsent(go.target(), object.id()) != null)
                throw new IOException("Missing or duplicate GameObject Transform: " + object.id());
        }
        var byTransform = new HashMap<ObjectId, List<EffectiveObject>>();
        for (var renderer : renderers) {
            Reference go = reference(renderer.fields().get("m_GameObject"), "Renderer.m_GameObject");
            ObjectId transform = goTransforms.get(go.target());
            if (transform == null) throw new IOException("Renderer has no resolved Transform: " + renderer.id());
            byTransform.computeIfAbsent(transform, ignored -> new ArrayList<>()).add(renderer);
        }
        var output = new ArrayList<UnityAvatarScene.Node>();
        var indices = new HashMap<ObjectId, Integer>();
        var names = new HashSet<String>();
        var active = new HashMap<ObjectId, Boolean>();
        var materialCache = new HashMap<UnityAssetGraph.ObjectKey, UnityMaterialAdapter.Material>();
        var warnings = new java.util.LinkedHashSet<String>();
        var visiting = new HashSet<ObjectId>();
        for (var id : transforms.keySet()) append(id, prefab, transforms, byTransform, modelGuid, model,
                graph, output, indices, names, active, materialCache, warnings, visiting, control, 0);
        long scripts = prefab.objects().values().stream().filter(o -> o.classId() == 114).count();
        if (scripts != 0) warnings.add("UNCONVERTED_COMPONENTS: " + scripts + " MonoBehaviours; source scripts are not executed");
        warnings.add("UNCONVERTED: VRChat controllers, menus, PhysBones and Humanoid Muscle animations");
        warnings.add("ACTIONS: Minecraft body motion supports RigWorks DEFAULT; supported source BlendShape clips remain manually selectable");
        if (output.stream().allMatch(n -> n.primitives().isEmpty())) throw new IOException("Avatar has no active renderable geometry");
        var animationNodes = new LinkedHashMap<String, String>();
        var duplicatePaths = new HashSet<String>();
        String[] gameObjects = new String[output.size()], paths = new String[output.size()];
        for (var transform : transforms.entrySet()) {
            var go = prefab.object(reference(transform.getValue().fields().get("m_GameObject"), "m_GameObject").target());
            gameObjects[indices.get(transform.getKey())] = String.valueOf(go.fields().getOrDefault("m_Name", ""));
        }
        for (int i = 0; i < output.size(); i++) {
            var node = output.get(i);
            paths[i] = node.parent() < 0 ? "" : (paths[node.parent()].isEmpty() ? "" : paths[node.parent()] + "/") + gameObjects[i];
            if (animationNodes.putIfAbsent(paths[i], node.name()) != null) duplicatePaths.add(paths[i]);
        }
        for (String path : duplicatePaths) { animationNodes.remove(path); warnings.add("AMBIGUOUS_ANIMATION_PATH: " + path); }
        return new Result(new UnityAvatarScene(output, roleBindings, List.copyOf(warnings)), model.scene(), sourceAsset, prefab, animationNodes);
    }

    private static void append(ObjectId id, UnityPrefabResolver.Result prefab, Map<ObjectId, EffectiveObject> transforms,
                                Map<ObjectId, List<EffectiveObject>> renderers, String modelGuid, Model model,
                                UnityAssetGraph graph, List<UnityAvatarScene.Node> output, Map<ObjectId, Integer> indices,
                                Set<String> names, Map<ObjectId, Boolean> active,
                                Map<UnityAssetGraph.ObjectKey, UnityMaterialAdapter.Material> materialCache,
                                Set<String> warnings, Set<ObjectId> visiting, AvatarImportControl control, int depth) throws IOException {
        control.checkCancelled();
        if (indices.containsKey(id)) return;
        if (depth > 128 || !visiting.add(id)) throw new IOException("Cyclic or excessively deep avatar Transform tree");
        var transform = transforms.get(id);
        Reference father = reference(transform.fields().get("m_Father"), "Transform.m_Father");
        int parent = -1;
        if (!father.isNull()) {
            if (father.target() == null || !transforms.containsKey(father.target()))
                throw new IOException("Unresolved avatar Transform parent: " + id);
            append(father.target(), prefab, transforms, renderers, modelGuid, model, graph, output, indices,
                    names, active, materialCache, warnings, visiting, control, depth + 1);
            parent = indices.get(father.target());
        }
        Reference goRef = reference(transform.fields().get("m_GameObject"), "Transform.m_GameObject");
        var go = prefab.object(goRef.target());
        if (go == null) throw new IOException("Missing Transform GameObject: " + id);
        boolean enabled = number(go.fields().getOrDefault("m_IsActive", 1), "m_IsActive") != 0
                && (father.isNull() || active.getOrDefault(father.target(), true));
        var imported = modelGuid.equals(transform.source().guid()) ? model.imported().bindings().get(transform.source().fileId()) : null;
        String name = imported == null ? "rw_unity_" + output.size() + "_" + go.fields().getOrDefault("m_Name", "node")
                : imported.node().getName();
        if (!names.add(name)) throw new IOException("Multiple source instances or ambiguous skeleton node: " + name);
        var position = vector(transform.fields().get("m_LocalPosition"), new Vector3f());
        var scale = vector(transform.fields().get("m_LocalScale"), new Vector3f(1));
        var rotation = quaternion(transform.fields().get("m_LocalRotation"));
        var local = new Matrix4f().translationRotateScale(position, rotation, scale);
        if (!local.isFinite() || Math.abs(local.determinant()) < 1e-12) throw new IOException("Singular avatar Transform: " + name);
        var primitives = new ArrayList<UnityAvatarScene.Primitive>();
        if (enabled) for (var renderer : renderers.getOrDefault(id, List.of())) {
            if (number(renderer.fields().getOrDefault("m_Enabled", 1), "m_Enabled") == 0) continue;
            var binding = model.imported().bindings().get(renderer.source().fileId());
            if (binding == null) throw new IOException("Missing renderer source identity: " + renderer.id());
            Reference meshRef = reference(renderer.fields().get("m_Mesh"), "Renderer.m_Mesh");
            var effectiveMesh = meshRef.target() == null ? null : prefab.object(meshRef.target());
            if (effectiveMesh == null || !effectiveMesh.source().guid().equals(modelGuid)
                    || !binding.equals(model.imported().bindings().get(effectiveMesh.source().fileId())))
                throw new IOException("Renderer mesh replacement requires a supported mesh adapter: " + renderer.id());
            List<?> materials = array(renderer.fields().get("m_Materials"), "m_Materials");
            if (materials.size() != binding.primitives().size())
                throw new IOException("Material slot/submesh count differs: " + renderer.id());
            List<?> weights = renderer.fields().containsKey("m_BlendShapeWeights")
                    ? array(renderer.fields().get("m_BlendShapeWeights"), "m_BlendShapeWeights") : List.of();
            if (weights.size() != binding.morphNames().size()) throw new IOException("Morph slot count differs: " + renderer.id());
            var morphWeights = new LinkedHashMap<String, Double>();
            for (int i = 0; i < weights.size(); i++) {
                double weight = number(weights.get(i), "Morph weight") / 100;
                if (Math.abs(weight) > 100) throw new IOException("Morph weight exceeds supported conversion range");
                morphWeights.put(binding.morphNames().get(i), weight);
            }
            for (int slot = 0; slot < binding.primitives().size(); slot++) {
                Reference materialRef = reference(materials.get(slot), "m_Materials[" + slot + "]");
                var effectiveMaterial = materialRef.target() == null ? null : prefab.object(materialRef.target());
                var key = effectiveMaterial == null ? new UnityAssetGraph.ObjectKey(materialRef.guid(), materialRef.fileId()) : effectiveMaterial.source();
                var material = materialCache.get(key);
                if (material == null) {
                    var asset = graph.entries().get(key.guid());
                    if (asset == null || asset.kind() != UnityAssetGraph.Kind.MATERIAL)
                        throw new IOException("A source .mat is required for renderer material: " + key);
                    material = UnityMaterialAdapter.read(graph, asset, key.fileId());
                    materialCache.put(key, material); warnings.addAll(material.warnings());
                }
                var mesh = model.scene().getMeshes().get(binding.primitives().get(slot));
                var resolvedWeights = new LinkedHashMap<String, Double>();
                var consumed = new HashSet<String>();
                for (var target : mesh.getMorphTargets()) {
                    String actual = target.getName();
                    String sourceName = morphWeights.containsKey(actual) ? actual : mesh.getMorphTargetAliases().get(actual);
                    if (sourceName == null || !morphWeights.containsKey(sourceName) || !consumed.add(sourceName))
                        throw new IOException("Ambiguous or missing Unity Morph binding mesh=" + mesh.getName() + " target=" + actual);
                    resolvedWeights.put(actual, morphWeights.get(sourceName));
                }
                if (!consumed.equals(morphWeights.keySet())) throw new IOException("Source Morph names differ from imported mesh: " + mesh.getName());
                primitives.add(new UnityAvatarScene.Primitive(mesh, model.imported().globalScale(), material, resolvedWeights));
            }
        }
        indices.put(id, output.size()); active.put(id, enabled);
        output.add(new UnityAvatarScene.Node(name, parent, local, primitives)); visiting.remove(id);
    }

    private static Reference reference(Object value, String field) throws IOException {
        if (value == null) return new Reference(null, "", 0, null);
        if (!(value instanceof Reference reference)) throw new IOException("Expected resolved reference: " + field);
        return reference;
    }
    private static List<?> array(Object value, String field) throws IOException {
        if (!(value instanceof List<?> list)) throw new IOException("Expected array: " + field);
        return list;
    }
    private static Vector3f vector(Object value, Vector3f fallback) throws IOException {
        if (value == null) return fallback;
        if (!(value instanceof Map<?, ?> fields)) throw new IOException("Expected Transform vector");
        return new Vector3f((float) number(fields.get("x"), "x"), (float) number(fields.get("y"), "y"), (float) number(fields.get("z"), "z"));
    }
    private static Quaternionf quaternion(Object value) throws IOException {
        if (value == null) return new Quaternionf();
        if (!(value instanceof Map<?, ?> fields)) throw new IOException("Expected Transform quaternion");
        var rotation = new Quaternionf((float) number(fields.get("x"), "qx"), (float) number(fields.get("y"), "qy"),
                (float) number(fields.get("z"), "qz"), (float) number(fields.get("w"), "qw"));
        if (rotation.lengthSquared() < 1e-8 || Math.abs(rotation.lengthSquared() - 1) > .01)
            throw new IOException("Invalid Transform quaternion");
        return rotation.normalize();
    }
    private static double number(Object value, String field) throws IOException {
        try {
            double number = value instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(value));
            if (Double.isFinite(number)) return number;
        } catch (NumberFormatException ignored) { }
        throw new IOException("Expected finite number: " + field + " = " + value);
    }
}
