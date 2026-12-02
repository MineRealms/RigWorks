package cn.minerealms.rigworks.unity.graph;

import cn.minerealms.rigworks.unity.archive.UnityPackageArchive;
import cn.minerealms.rigworks.unity.archive.UnityPackageEntry;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Immutable static inspection; resolving an asset does not imply its Unity subobjects were decoded. */
public final class UnityAssetGraph {
    public enum Kind { PREFAB, SCENE, MODEL, MATERIAL, TEXTURE, ANIMATION, CONTROLLER, AVATAR_MASK, SCRIPT, ASSEMBLY, SHADER, SETTINGS, DIRECTORY, OTHER }
    public enum Encoding { UNITY_YAML, SOURCE_OR_BINARY, UNSUPPORTED_SERIALIZED, INVALID_YAML, DEFERRED_ANIMATION }
    public enum Resolution { NULL, LOCAL, EXTERNAL, BUILTIN, DEFERRED_SUBASSET, MISSING_ASSET, MISSING_OBJECT }
    public enum Severity { INFO, WARNING, ERROR }

    public record Limits(int maxFileBytes, long maxTotalBytes, int maxDocuments, int maxDepth,
                         int maxNodes, int maxReferences, int maxDiagnostics) {
        public Limits {
            if (maxFileBytes < 1 || maxFileBytes > 64 * 1024 * 1024 || maxTotalBytes < maxFileBytes || maxTotalBytes > 1024L * 1024 * 1024
                    || maxDocuments < 1 || maxDocuments > 1_000_000 || maxDepth < 2 || maxDepth > 128
                    || maxNodes < 1 || maxNodes > 8_000_000 || maxReferences < 1 || maxReferences > 1_000_000
                    || maxDiagnostics < 1 || maxDiagnostics > 100_000) throw new IllegalArgumentException("Invalid Unity graph limits");
        }
        public static Limits defaults() { return new Limits(16 * 1024 * 1024, 64L * 1024 * 1024, 100_000, 64, 2_000_000, 500_000, 10_000); }
    }

    public record ObjectKey(String guid, long fileId) {
        public ObjectKey { guid = Objects.requireNonNull(guid).toLowerCase(Locale.ROOT); }
    }
    public record UnityObject(long classId, long fileId, boolean stripped, String type, Map<String, Object> fields) {
        public UnityObject { fields = immutableMap(fields); }
    }
    public record Asset(UnityPackageEntry entry, Kind kind, Encoding encoding, Map<Long, UnityObject> objects, Map<String, Object> metadata) {
        public Asset { objects = immutableMap(objects); metadata = immutableMap(metadata); }
    }
    public record Reference(ObjectKey source, String field, ObjectKey target, Integer type, Resolution resolution) {}
    public record Diagnostic(Severity severity, String code, String assetPath, long fileId, String field, String message) {}
    /** Indexed dependencies can be complete while their imported Unity subobjects still need resolution. */
    public record AvatarCandidate(String guid, String assetPath, long rootFileId, String rootName, int score,
                                  List<String> reasons, boolean dependenciesComplete, boolean needsUnityWorker) {
        public AvatarCandidate { reasons = List.copyOf(reasons); }
    }
    private record RawReference(ObjectKey source, String field, ObjectKey target, Integer type) {}

    private final Map<String, Asset> entries;
    private final List<Reference> references;
    private final List<AvatarCandidate> candidates;
    private final List<Diagnostic> diagnostics;

    private UnityAssetGraph(Map<String, Asset> entries, List<Reference> references, List<AvatarCandidate> candidates, List<Diagnostic> diagnostics) {
        this.entries = immutableMap(entries);
        this.references = List.copyOf(references);
        this.candidates = List.copyOf(candidates);
        this.diagnostics = List.copyOf(diagnostics);
    }

    public Map<String, Asset> entries() { return entries; }
    public List<Reference> references() { return references; }
    public List<AvatarCandidate> candidates() { return candidates; }
    public List<Diagnostic> diagnostics() { return diagnostics; }
    public boolean hasErrors() { return diagnostics.stream().anyMatch(d -> d.severity() == Severity.ERROR); }

    /** Animation libraries stay on disk during inspection; decode one bounded clip only when converting. */
    public static List<UnityObject> readAnimation(Asset asset,BooleanSupplier cancelled) throws IOException {
        if(asset.kind()!=Kind.ANIMATION||asset.encoding()!=Encoding.DEFERRED_ANIMATION)
            return List.copyOf(asset.objects().values());
        var limits=new Limits(1024*1024,1024*1024,32,64,100_000,50_000,1000);
        var budget=new UnityYamlReader.Budget(limits,cancelled);
        var objects=new LinkedHashMap<Long,UnityObject>();
        for(var doc:UnityYamlReader.documents(asset.entry().assetPath(),UnityYamlReader.read(asset.entry().asset(),budget),budget)) {
            if(objects.putIfAbsent(doc.fileId(),new UnityObject(doc.classId(),doc.fileId(),doc.stripped(),doc.type(),doc.fields()))!=null)
                throw new IOException("Duplicate Unity animation fileID "+doc.fileId()+" in "+asset.entry().assetPath());
        }
        return List.copyOf(objects.values());
    }

    static UnityAssetGraph modelProjection(UnityAssetGraph source, Asset prefab, AvatarCandidate selected) {
        var entries = new LinkedHashMap<>(source.entries()); entries.put(prefab.entry().guid(), prefab);
        // This is a converter input view, not a new inspection report or dependency-completeness claim.
        return new UnityAssetGraph(entries, List.of(), List.of(selected), List.of());
    }

    public static UnityAssetGraph analyze(UnityPackageArchive archive, BooleanSupplier cancelled) throws IOException {
        Objects.requireNonNull(archive);
        return analyze(archive.byGuid(), Limits.defaults(), cancelled);
    }

    public static UnityAssetGraph analyze(UnityPackageArchive archive, Limits limits, BooleanSupplier cancelled) throws IOException {
        return analyze(archive.byGuid(), limits, cancelled);
    }

    /** Also accepts an existing extracted project index, without archive payload retention. */
    public static UnityAssetGraph analyze(Map<String, UnityPackageEntry> source, Limits limits, BooleanSupplier cancelled) throws IOException {
        Objects.requireNonNull(source); Objects.requireNonNull(limits); Objects.requireNonNull(cancelled);
        var budget = new UnityYamlReader.Budget(limits, cancelled);
        var entries = new LinkedHashMap<String, Asset>();
        var diagnostics = new ArrayList<Diagnostic>();
        for (UnityPackageEntry entry : source.values()) {
            budget.check();
            String guid = entry.guid().toLowerCase(Locale.ROOT);
            if (entries.containsKey(guid)) throw new IOException("Duplicate Unity graph GUID: " + guid);
            var objects = new LinkedHashMap<Long, UnityObject>();
            Map<String, Object> metadata = Map.of();
            Kind kind = classify(entry.assetPath(), entry.directory());
            Encoding encoding = Encoding.SOURCE_OR_BINARY;
            try {
                if (entry.meta() != null) metadata = UnityYamlReader.metadata(entry.assetPath() + ".meta", UnityYamlReader.read(entry.meta(), budget), budget);
                if (entry.asset() != null && serialized(kind)) {
                    if (yamlPrefix(entry)) {
                        if(kind==Kind.ANIMATION) {
                            encoding=Encoding.DEFERRED_ANIMATION;
                            diagnostic(diagnostics,limits,Severity.INFO,"DEFERRED_ANIMATION",entry.assetPath(),0,"",
                                    "Animation payload is read on conversion with a separate bounded budget; its references are not yet inspected");
                        } else {
                            encoding = Encoding.UNITY_YAML;
                            for (var doc : UnityYamlReader.documents(entry.assetPath(), UnityYamlReader.read(entry.asset(), budget), budget)) {
                                if (objects.putIfAbsent(doc.fileId(), new UnityObject(doc.classId(), doc.fileId(), doc.stripped(), doc.type(), doc.fields())) != null)
                                    throw new IOException("Duplicate Unity object fileID " + doc.fileId() + " in " + entry.assetPath());
                            }
                        }
                    } else {
                        encoding = Encoding.UNSUPPORTED_SERIALIZED;
                        diagnostic(diagnostics, limits, Severity.WARNING, "BINARY_REQUIRES_UNITY", entry.assetPath(), 0, "",
                                "Serialized asset is not supported Unity text YAML; use the Unity worker");
                    }
                }
            } catch (UnityYamlReader.LimitException | InterruptedIOException error) { throw error; }
            catch (IOException error) {
                encoding = Encoding.INVALID_YAML;
                objects.clear();
                diagnostic(diagnostics, limits, Severity.ERROR, "INVALID_YAML", entry.assetPath(), 0, "", error.getMessage());
            }
            entries.put(guid, new Asset(entry, kind, encoding, objects, metadata));
        }

        var pending = new ArrayList<RawReference>();
        for (var asset : entries.values()) {
            String guid = asset.entry().guid().toLowerCase(Locale.ROOT);
            collectReferences(asset.metadata(), new ObjectKey(guid, 0), "$meta", pending, budget, diagnostics, asset.entry().assetPath());
            for (var object : asset.objects().values())
                collectReferences(object.fields(), new ObjectKey(guid, object.fileId()), object.type(), pending, budget, diagnostics, asset.entry().assetPath());
        }
        var references = new ArrayList<Reference>(pending.size());
        for (RawReference raw : pending) {
            budget.check();
            var target = entries.get(raw.target().guid());
            Resolution resolution;
            if (raw.target().fileId() == 0) resolution = Resolution.NULL;
            else if (builtin(raw.target().guid())) resolution = Resolution.BUILTIN;
            else if (target == null) resolution = Resolution.MISSING_ASSET;
            else if (target.encoding() == Encoding.UNITY_YAML && !target.objects().containsKey(raw.target().fileId())) resolution = Resolution.MISSING_OBJECT;
            else if (target.encoding() != Encoding.UNITY_YAML) resolution = Resolution.DEFERRED_SUBASSET;
            else resolution = raw.source().guid().equals(raw.target().guid()) ? Resolution.LOCAL : Resolution.EXTERNAL;
            references.add(new Reference(raw.source(), raw.field(), raw.target(), raw.type(), resolution));
            if (resolution == Resolution.MISSING_ASSET || resolution == Resolution.MISSING_OBJECT)
                diagnostic(diagnostics, limits, Severity.WARNING, resolution.name(), entries.get(raw.source().guid()).entry().assetPath(),
                        raw.source().fileId(), raw.field(), "Unresolved reference " + raw.target().guid() + ":" + raw.target().fileId());
        }
        scripts(entries, diagnostics, limits, budget);
        var candidates = candidates(entries, references, diagnostics, budget);
        return new UnityAssetGraph(entries, references, candidates, diagnostics);
    }

    private static boolean yamlPrefix(UnityPackageEntry entry) throws IOException {
        try (var input = Files.newInputStream(entry.asset())) {
            String prefix = new String(input.readNBytes(256), StandardCharsets.UTF_8);
            if (prefix.startsWith("\ufeff")) prefix = prefix.substring(1);
            return prefix.startsWith("%YAML") || prefix.startsWith("--- !u!");
        }
    }

    private static boolean serialized(Kind kind) {
        return switch (kind) { case PREFAB, SCENE, MATERIAL, ANIMATION, CONTROLLER, AVATAR_MASK, SETTINGS -> true; default -> false; };
    }

    public static Kind classify(String path, boolean directory) {
        if (directory) return Kind.DIRECTORY;
        String name = path.toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1);
        return switch (extension) {
            case "prefab" -> Kind.PREFAB;
            case "unity" -> Kind.SCENE;
            case "fbx", "obj", "dae", "gltf", "glb", "blend" -> Kind.MODEL;
            case "mat" -> Kind.MATERIAL;
            case "png", "jpg", "jpeg", "tga", "tif", "tiff", "bmp", "psd", "exr", "hdr", "dds", "ktx", "webp" -> Kind.TEXTURE;
            case "anim" -> Kind.ANIMATION;
            case "controller", "overridecontroller" -> Kind.CONTROLLER;
            case "mask" -> Kind.AVATAR_MASK;
            case "cs" -> Kind.SCRIPT;
            case "dll" -> Kind.ASSEMBLY;
            case "shader", "shadergraph", "shadersubgraph", "cginc", "hlsl", "compute" -> Kind.SHADER;
            case "asset", "physicmaterial", "physicsmaterial2d", "rendertexture", "cubemap" -> Kind.SETTINGS;
            default -> Kind.OTHER;
        };
    }

    private static void collectReferences(Object value, ObjectKey source, String field, List<RawReference> output,
                                          UnityYamlReader.Budget budget, List<Diagnostic> diagnostics, String path) throws IOException {
        budget.check();
        if (field.length() > 4096) throw new UnityYamlReader.LimitException("Unity reference field path length budget exceeded in " + path);
        if (value instanceof Map<?, ?> map) {
            if (map.containsKey("fileID")) {
                try {
                    long id = UnityYamlReader.number(scalar(map.get("fileID")), "reference fileID", path + ":" + field);
                    String guid = map.containsKey("guid") ? scalar(map.get("guid")).toLowerCase(Locale.ROOT) : source.guid();
                    if (!guid.matches("[a-f0-9]{32}")) throw new IOException("Invalid reference GUID in " + path + ":" + field);
                    Integer type = map.containsKey("type") ? Integer.valueOf(scalar(map.get("type"))) : null;
                    budget.reference(field);
                    output.add(new RawReference(source, field, new ObjectKey(guid, id), type));
                } catch (UnityYamlReader.LimitException error) { throw error; }
                catch (IOException | NumberFormatException error) {
                    diagnostic(diagnostics, budget.limits, Severity.ERROR, "INVALID_REFERENCE", path, source.fileId(), field, error.getMessage());
                }
            }
            for (var item : map.entrySet()) collectReferences(item.getValue(), source, field + "." + item.getKey(), output, budget, diagnostics, path);
        } else if (value instanceof List<?> values) {
            for (int i = 0; i < values.size(); i++) collectReferences(values.get(i), source, field + "[" + i + "]", output, budget, diagnostics, path);
        }
    }

    private static String scalar(Object value) throws IOException {
        if (value instanceof String text) return text;
        throw new IOException("Unity reference field must be a scalar");
    }

    private static boolean builtin(String guid) {
        return guid.equals("0000000000000000f000000000000000") || guid.equals("0000000000000000e000000000000000");
    }

    private static void scripts(Map<String, Asset> entries, List<Diagnostic> diagnostics, Limits limits, UnityYamlReader.Budget budget) throws IOException {
        for (Asset asset : entries.values()) for (UnityObject object : asset.objects().values()) {
            budget.check();
            if (object.classId() != 114) continue;
            String script = scriptPath(entries, object);
            if (script.isEmpty()) diagnostic(diagnostics, limits, Severity.WARNING, "UNKNOWN_SCRIPT", asset.entry().assetPath(), object.fileId(),
                    "MonoBehaviour.m_Script", "MonoBehaviour type is missing or unresolved; its serialized fields are retained");
            else if (!knownScript(script)) diagnostic(diagnostics, limits, Severity.INFO, "SCRIPT_NOT_EVALUATED", asset.entry().assetPath(), object.fileId(),
                    "MonoBehaviour.m_Script", "Script is indexed but will not be executed: " + script);
        }
    }

    private static String scriptPath(Map<String, Asset> entries, UnityObject object) {
        String type = string(object.fields().get("m_EditorClassIdentifier"));
        Object script = object.fields().get("m_Script");
        if (script instanceof Map<?, ?> reference && reference.get("guid") instanceof String guid) {
            Asset target = entries.get(guid.toLowerCase(Locale.ROOT));
            if (target != null) return target.entry().assetPath() + (type.isEmpty() ? "" : " " + type);
        }
        return type;
    }

    private static boolean knownScript(String script) {
        String lower = scriptIdentity(script);
        return lower.contains("vrcavatardescriptor") || lower.contains("vrcphysbone") || lower.contains("vrccontact");
    }

    private static String scriptIdentity(String script) { return script.toLowerCase(Locale.ROOT).replace("_", ""); }

    private static List<AvatarCandidate> candidates(Map<String, Asset> entries, List<Reference> references,
                                                   List<Diagnostic> diagnostics, UnityYamlReader.Budget budget) throws IOException {
        var result = new ArrayList<AvatarCandidate>();
        var incomplete = new HashSet<String>();
        var workerRequired = new HashSet<String>();
        var dependents = new HashMap<String, Set<String>>();
        var byPath = new HashMap<String, String>();
        entries.forEach((guid, asset) -> byPath.put(asset.entry().assetPath(), guid));
        for (Reference reference : references) {
            if (reference.resolution() != Resolution.NULL && reference.resolution() != Resolution.BUILTIN)
                dependents.computeIfAbsent(reference.target().guid(), ignored -> new HashSet<>()).add(reference.source().guid());
            if (reference.resolution() == Resolution.MISSING_ASSET || reference.resolution() == Resolution.MISSING_OBJECT)
                incomplete.add(reference.source().guid());
            if (reference.resolution() == Resolution.DEFERRED_SUBASSET || reference.resolution() == Resolution.MISSING_ASSET
                    || reference.resolution() == Resolution.MISSING_OBJECT)
                workerRequired.add(reference.source().guid());
        }
        for (Diagnostic diagnostic : diagnostics) if (diagnostic.severity() == Severity.ERROR) {
            String guid = byPath.get(diagnostic.assetPath());
            if (guid != null) { incomplete.add(guid); workerRequired.add(guid); }
        }
        for (var entry : entries.entrySet()) {
            budget.check();
            Asset asset = entry.getValue();
            if (asset.encoding() == Encoding.UNSUPPORTED_SERIALIZED || asset.encoding() == Encoding.INVALID_YAML || asset.encoding()==Encoding.DEFERRED_ANIMATION
                    || asset.objects().values().stream().anyMatch(object -> object.classId() == 1001 || object.stripped()))
                workerRequired.add(entry.getKey());
        }
        propagateDependents(incomplete, dependents, budget);
        propagateDependents(workerRequired, dependents, budget);
        for (Asset asset : entries.values()) {
            budget.check();
            if (asset.kind() != Kind.PREFAB && asset.kind() != Kind.SCENE) continue;
            var gameObjects = new LinkedHashMap<Long, UnityObject>();
            var transforms = new HashMap<Long, UnityObject>();
            for (UnityObject object : asset.objects().values()) {
                if (object.classId() == 1) gameObjects.put(object.fileId(), object);
                if (object.classId() == 4 || object.classId() == 224) transforms.put(object.fileId(), object);
            }
            var roots = new LinkedHashSet<Long>();
            var transformOwners = new HashMap<Long, Long>();
            var parents = new HashMap<Long, Long>();
            var rootForObject = new HashMap<Long, Long>();
            for (UnityObject transform : transforms.values()) {
                long gameObject = localId(transform.fields().get("m_GameObject"));
                if (localId(transform.fields().get("m_Father")) == 0 && gameObjects.containsKey(gameObject)) roots.add(gameObject);
                transformOwners.put(transform.fileId(), gameObject);
            }
            for (UnityObject transform : transforms.values())
                parents.put(localId(transform.fields().get("m_GameObject")), transformOwners.getOrDefault(localId(transform.fields().get("m_Father")), 0L));
            if (roots.isEmpty() && asset.kind() == Kind.PREFAB) roots.add(0L);
            for (long gameObject : gameObjects.keySet()) assignRoot(gameObject, roots, parents, rootForObject, budget);
            var classes = new HashMap<Long, Set<Long>>();
            var descriptorRoots = new HashSet<Long>();
            boolean unresolvedPrefab = false;
            for (UnityObject object : asset.objects().values()) {
                budget.check();
                unresolvedPrefab |= object.classId() == 1001 || object.stripped();
                long owner = localId(object.fields().get("m_GameObject"));
                long root = roots.contains(0L) ? 0 : rootForObject.getOrDefault(owner, 0L);
                if (!roots.contains(root)) continue;
                classes.computeIfAbsent(root, ignored -> new HashSet<>()).add(object.classId());
                if (object.classId() == 114 && scriptIdentity(scriptPath(entries, object)).contains("vrcavatardescriptor"))
                    descriptorRoots.add(root);
            }
            for (long root : roots) {
                var reasons = new ArrayList<String>();
                int score = asset.kind() == Kind.PREFAB ? 1 : 0;
                String name = gameObjects.containsKey(root) ? string(gameObjects.get(root).fields().get("m_Name")) : fileName(asset.entry().assetPath());
                boolean descriptor = descriptorRoots.contains(root);
                Set<Long> rootClasses = classes.getOrDefault(root, Set.of());
                boolean skinned = rootClasses.contains(137L), animator = rootClasses.contains(95L);
                if (descriptor) { score += 200; reasons.add("Avatar Descriptor type/path heuristic"); }
                if (asset.entry().assetPath().toLowerCase(Locale.ROOT).contains("prefab-id-v1_avtr_")) { score += 100; reasons.add("VRChat prefab naming marker"); }
                if (skinned) { score += 30; reasons.add("SkinnedMeshRenderer"); }
                if (animator) { score += 30; reasons.add("Animator"); }
                if (root == 0) reasons.add("Effective Prefab instance requires Unity resolution");
                if (unresolvedPrefab) reasons.add("Nested/variant or stripped Prefab instance");
                boolean unresolvedDependencies = workerRequired.contains(asset.entry().guid().toLowerCase(Locale.ROOT));
                if (unresolvedDependencies) reasons.add("Unresolved Unity objects or imported subasset dependencies");
                if (asset.kind() == Kind.SCENE && !descriptor && !skinned) continue;
                result.add(new AvatarCandidate(asset.entry().guid(), asset.entry().assetPath(), root, name, score, reasons,
                        !incomplete.contains(asset.entry().guid().toLowerCase(Locale.ROOT)) && asset.encoding() == Encoding.UNITY_YAML,
                        root == 0 || unresolvedPrefab || unresolvedDependencies || asset.encoding() != Encoding.UNITY_YAML));
            }
        }
        result.sort(Comparator.comparingInt(AvatarCandidate::score).reversed().thenComparing(AvatarCandidate::assetPath).thenComparingLong(AvatarCandidate::rootFileId));
        return List.copyOf(result);
    }

    private static void propagateDependents(Set<String> affected, Map<String, Set<String>> dependents,
                                            UnityYamlReader.Budget budget) throws IOException {
        var pending = new ArrayDeque<>(affected);
        while (!pending.isEmpty()) {
            budget.check();
            for (String guid : dependents.getOrDefault(pending.remove(), Set.of()))
                if (affected.add(guid)) pending.add(guid);
        }
    }

    private static void assignRoot(long gameObject, Set<Long> roots, Map<Long, Long> parents, Map<Long, Long> cache,
                                   UnityYamlReader.Budget budget) throws IOException {
        var path = new LinkedHashSet<Long>();
        long current = gameObject, root = 0;
        while (current != 0) {
            budget.check();
            if (roots.contains(current)) { root = current; break; }
            if (cache.containsKey(current)) { root = cache.get(current); break; }
            if (!path.add(current)) break;
            current = parents.getOrDefault(current, 0L);
        }
        cache.put(gameObject, root);
        for (long value : path) cache.put(value, root);
    }

    private static long localId(Object value) {
        if (value instanceof Map<?, ?> map && !map.containsKey("guid") && map.get("fileID") instanceof String text)
            try { return Long.parseLong(text); } catch (NumberFormatException ignored) { return 0; }
        return 0;
    }

    private static String string(Object value) { return value instanceof String text ? text : ""; }
    private static String fileName(String path) { int slash = path.lastIndexOf('/'); return path.substring(slash + 1); }

    private static <K, V> Map<K, V> immutableMap(Map<K, V> values) { return Collections.unmodifiableMap(new LinkedHashMap<>(values)); }

    private static void diagnostic(List<Diagnostic> diagnostics, Limits limits, Severity severity, String code,
                                   String path, long fileId, String field, String message) throws IOException {
        if (diagnostics.size() >= limits.maxDiagnostics()) throw new UnityYamlReader.LimitException("Unity diagnostic budget exceeded");
        diagnostics.add(new Diagnostic(severity, code, path, fileId, bounded(field), bounded(message)));
    }

    private static String bounded(String value) { return value == null ? "" : value.length() <= 4096 ? value : value.substring(0, 4096) + "..."; }

    /** Reachability is iterative and cycle-safe; source assets are included in the returned set. */
    public Set<String> dependencies(String guid) {
        var adjacency = new HashMap<String, Set<String>>();
        for (Reference reference : references) if (reference.resolution() != Resolution.NULL && reference.resolution() != Resolution.BUILTIN)
            adjacency.computeIfAbsent(reference.source().guid(), ignored -> new LinkedHashSet<>()).add(reference.target().guid());
        var result = new LinkedHashSet<String>();
        var pending = new ArrayDeque<String>();
        pending.add(guid.toLowerCase(Locale.ROOT));
        while (!pending.isEmpty()) {
            String value = pending.remove();
            if (result.add(value)) pending.addAll(adjacency.getOrDefault(value, Set.of()));
        }
        return Collections.unmodifiableSet(result);
    }

    /** Compact report deliberately excludes raw fields and host filesystem paths. */
    public JsonObject summary() {
        var root = new JsonObject();
        root.addProperty("format", "rigworks.unity-inspection");
        root.addProperty("version", 1);
        root.addProperty("conversionComplete", false);
        root.addProperty("assets", entries.size());
        root.addProperty("objects", entries.values().stream().mapToInt(a -> a.objects().size()).sum());
        root.addProperty("references", references.size());
        root.addProperty("errors", diagnostics.stream().filter(d -> d.severity() == Severity.ERROR).count());
        root.addProperty("warnings", diagnostics.stream().filter(d -> d.severity() == Severity.WARNING).count());
        var counts = new JsonObject();
        for (Kind kind : Kind.values()) {
            long count = entries.values().stream().filter(a -> a.kind() == kind).count();
            if (count > 0) counts.addProperty(kind.name().toLowerCase(Locale.ROOT), count);
        }
        root.add("kinds", counts);
        var avatars = new JsonArray();
        for (AvatarCandidate candidate : candidates.stream().limit(100).toList()) {
            var value = new JsonObject();
            value.addProperty("guid", candidate.guid()); value.addProperty("assetPath", candidate.assetPath());
            value.addProperty("rootFileId", candidate.rootFileId()); value.addProperty("rootName", candidate.rootName());
            value.addProperty("score", candidate.score()); value.addProperty("dependenciesComplete", candidate.dependenciesComplete());
            value.addProperty("needsUnityWorker", candidate.needsUnityWorker());
            var reasons = new JsonArray(); candidate.reasons().forEach(reasons::add); value.add("reasons", reasons);
            avatars.add(value);
        }
        root.add("candidates", avatars);
        root.addProperty("candidateCount", candidates.size());
        var messages = new JsonArray();
        for (Diagnostic diagnostic : diagnostics.stream().limit(200).toList()) {
            var value = new JsonObject();
            value.addProperty("severity", diagnostic.severity().name()); value.addProperty("code", diagnostic.code());
            value.addProperty("assetPath", diagnostic.assetPath()); value.addProperty("fileId", diagnostic.fileId());
            value.addProperty("field", diagnostic.field()); value.addProperty("message", diagnostic.message()); messages.add(value);
        }
        root.add("diagnostics", messages);
        root.addProperty("diagnosticCount", diagnostics.size());
        return root;
    }
}
