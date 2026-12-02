package cn.minerealms.rigworks.unity.graph;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Explicit model-only import, retaining the selected FBX instance's source property overrides. */
public final class UnityModelPrefabProjection {
    public record Result(UnityAssetGraph graph, UnityAssetGraph.AvatarCandidate candidate, List<String> warnings) {
        public Result { warnings = List.copyOf(warnings); }
    }
    private UnityModelPrefabProjection() {}

    public static Result project(UnityAssetGraph graph, UnityAssetGraph.AvatarCandidate selected) throws IOException {
        var asset = graph.entries().get(selected.guid());
        if (asset == null || asset.kind() != UnityAssetGraph.Kind.PREFAB || asset.encoding() != UnityAssetGraph.Encoding.UNITY_YAML)
            throw new IOException("FBX-only mode requires a text Prefab with one direct Humanoid FBX instance");
        var matches = new ArrayList<UnityAssetGraph.UnityObject>();
        String sourceGuid = null;
        for (var object : asset.objects().values()) if (object.classId() == 1001
                && object.fields().get("m_SourcePrefab") instanceof Map<?, ?> reference) {
            var source = graph.entries().get(String.valueOf(reference.get("guid")));
            if (source != null && source.kind() == UnityAssetGraph.Kind.MODEL) {
                if (source.metadata().get("ModelImporter") instanceof Map<?, ?> importer
                        && importer.get("humanDescription") instanceof Map<?, ?> human
                        && human.get("human") instanceof List<?> bones && !bones.isEmpty()) {
                    matches.add(object); sourceGuid = source.entry().guid();
                }
            }
        }
        if (matches.size() != 1) throw new IOException("FBX-only mode requires exactly one direct Humanoid FBX instance; found " + matches.size());
        var instance = matches.get(0);
        if (!(instance.fields().get("m_Modification") instanceof Map<?, ?> input)) throw new IOException("Missing FBX instance modifications");
        var warnings = new ArrayList<String>();
        var modification = new LinkedHashMap<String, Object>(); input.forEach((key, value) -> modification.put(String.valueOf(key), value));
        modification.put("m_TransformParent", Map.of("fileID", 0));
        int additions = count(input.get("m_AddedGameObjects")) + count(input.get("m_AddedComponents"));
        modification.put("m_AddedGameObjects", List.of()); modification.put("m_AddedComponents", List.of());
        var overrides = new ArrayList<Object>();
        if (input.get("m_Modifications") instanceof List<?> list) for (var value : list) {
            if (!(value instanceof Map<?, ?> override) || !(override.get("target") instanceof Map<?, ?> target))
                throw new IOException("Invalid FBX instance property override");
            if (!sourceGuid.equals(String.valueOf(target.get("guid"))))
                throw new IOException("FBX instance override targets another source; use full Prefab mode");
            if (override.get("objectReference") instanceof Map<?, ?> ref && nonzero(ref.get("fileID"))
                    && (!ref.containsKey("guid") || String.valueOf(ref.get("guid")).matches("0*"))) {
                UnityAssetGraph.UnityObject alias;
                try { alias = asset.objects().get(Long.parseLong(ref.get("fileID").toString())); }
                catch (NumberFormatException invalid) { throw new IOException("Invalid local override reference", invalid); }
                if (alias == null || !alias.stripped() || !(alias.fields().get("m_CorrespondingSourceObject") instanceof Map<?, ?> source)
                        || !sourceGuid.equals(String.valueOf(source.get("guid"))))
                    throw new IOException("FBX-only mode cannot retain a local object-reference override: " + override.get("propertyPath"));
                var remapped = new LinkedHashMap<String, Object>(); override.forEach((key, element) -> remapped.put(String.valueOf(key), element));
                remapped.put("objectReference", source); overrides.add(remapped);
            } else overrides.add(value);
        }
        modification.put("m_Modifications", overrides);
        var fields = new LinkedHashMap<>(instance.fields()); fields.put("m_Modification", modification);
        fields.put("m_CorrespondingSourceObject", Map.of("fileID", 0)); fields.put("m_PrefabInstance", Map.of("fileID", 0));
        var projected = new UnityAssetGraph.UnityObject(1001, instance.fileId(), false, "PrefabInstance", fields);
        var prefab = new UnityAssetGraph.Asset(asset.entry(), asset.kind(), asset.encoding(), Map.of(instance.fileId(), projected), asset.metadata());
        var candidate = new UnityAssetGraph.AvatarCandidate(selected.guid(), selected.assetPath(), 0, selected.rootName(), selected.score(),
                List.of("Explicit FBX-only source projection"), false, true);
        warnings.add("FBX_ONLY: retained one Humanoid FBX instance and its model property overrides; nested Prefabs and added components/objects are excluded");
        warnings.add("OMITTED_ADDITIONS: " + additions + "; missing third-party content is not reconstructed");
        return new Result(UnityAssetGraph.modelProjection(graph, prefab, candidate), candidate, warnings);
    }
    private static int count(Object value) { return value instanceof List<?> list ? list.size() : 0; }
    private static boolean nonzero(Object value) { return value != null && !value.toString().equals("0"); }
}
