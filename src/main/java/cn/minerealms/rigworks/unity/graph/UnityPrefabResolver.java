package cn.minerealms.rigworks.unity.graph;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Expands supported serialized Prefab operations without executing package scripts. */
public final class UnityPrefabResolver {
    public record ObjectId(String instancePath, String guid, long fileId) {
        public ObjectId {
            Objects.requireNonNull(instancePath);
            guid = Objects.requireNonNull(guid).toLowerCase(Locale.ROOT);
        }
    }

    /** A null target is a null reference or an external asset, distinguished by fileId. */
    public record Reference(ObjectId target, String guid, long fileId, Integer type) {
        public Reference { guid = Objects.requireNonNull(guid).toLowerCase(Locale.ROOT); }
        public boolean isNull() { return fileId == 0; }
        public boolean isExternal() { return target == null && fileId != 0; }
    }

    public record EffectiveObject(ObjectId id, UnityAssetGraph.ObjectKey source, long classId,
                                  String type, Map<String, Object> fields) {
        public EffectiveObject { fields = immutableMap(fields); }
    }

    /** Objects are restricted to the selected GameObject subtree, plus its referenced imported subassets. */
    public record Result(ObjectId root, Map<ObjectId, EffectiveObject> objects,
                         Map<Long, ObjectId> localObjects) {
        public Result {
            objects = Collections.unmodifiableMap(new LinkedHashMap<>(objects));
            localObjects = Collections.unmodifiableMap(new LinkedHashMap<>(localObjects));
        }
        public EffectiveObject object(ObjectId id) { return objects.get(id); }
    }

    @FunctionalInterface
    public interface ImportedObjects {
        /** Return exact Unity local fileIDs, never IDs inferred solely from a node name. */
        Map<Long, UnityAssetGraph.UnityObject> load(UnityAssetGraph.Asset asset, BooleanSupplier cancelled) throws IOException;
    }

    public record Limits(int maxDepth, int maxInstances, int maxObjects, int maxArraySize,
                         int maxValues, int maxModifications) {
        public Limits {
            if (maxDepth < 1 || maxDepth > 128 || maxInstances < 1 || maxInstances > 100_000
                    || maxObjects < 1 || maxObjects > 1_000_000 || maxArraySize < 1 || maxArraySize > 1_000_000
                    || maxValues < 1 || maxValues > 16_000_000 || maxModifications < 1 || maxModifications > 2_000_000)
                throw new IllegalArgumentException("Invalid Prefab resolver limits");
        }
        public static Limits defaults() { return new Limits(64, 4096, 200_000, 100_000, 4_000_000, 1_000_000); }
    }

    private UnityPrefabResolver() {}

    public static Result resolve(UnityAssetGraph graph, String sourceGuid, long rootFileId,
                                 ImportedObjects imported, BooleanSupplier cancelled) throws IOException {
        return resolve(graph, sourceGuid, rootFileId, imported, Limits.defaults(), cancelled);
    }

    public static Result resolve(UnityAssetGraph graph, String sourceGuid, long rootFileId,
                                 ImportedObjects imported, Limits limits, BooleanSupplier cancelled) throws IOException {
        var resolver = new Resolver(graph, imported, limits, cancelled);
        Scope scope = resolver.expand(sourceGuid.toLowerCase(Locale.ROOT), "root", new LinkedHashSet<>());
        resolver.aliases(scope);
        resolver.apply(scope);
        return resolver.finish(scope, rootFileId);
    }

    private record Pending(Scope origin, String guid, long fileId, Integer type) {}
    private record Operation(UnityAssetGraph.UnityObject instance, Scope child) {}
    private static final Set<String> BOOKKEEPING = Set.of("m_CorrespondingSourceObject", "m_PrefabInstance", "m_PrefabAsset");

    private static final class MutableObject {
        final ObjectId id;
        final UnityAssetGraph.ObjectKey source;
        final long classId;
        final String type;
        final Map<String, Object> fields;
        MutableObject(ObjectId id, UnityAssetGraph.UnityObject source, Map<String, Object> fields) {
            this.id = id; this.source = new UnityAssetGraph.ObjectKey(id.guid(), source.fileId());
            this.classId = source.classId(); this.type = source.type(); this.fields = fields;
        }
    }

    private static final class Scope {
        final String guid;
        final String path;
        final Map<Long, UnityAssetGraph.UnityObject> source;
        final Map<Long, ObjectId> local = new LinkedHashMap<>();
        final Map<Long, Scope> children = new LinkedHashMap<>();
        final List<Operation> operations = new ArrayList<>();
        final Map<UnityAssetGraph.ObjectKey, Set<ObjectId>> referenceCache = new LinkedHashMap<>();
        Scope(String guid, String path, Map<Long, UnityAssetGraph.UnityObject> source) {
            this.guid = guid; this.path = path; this.source = source;
        }
    }

    private static final class Resolver {
        final UnityAssetGraph graph;
        final ImportedObjects imported;
        final Limits limits;
        final BooleanSupplier cancelled;
        final Map<ObjectId, MutableObject> objects = new LinkedHashMap<>();
        final Set<ObjectId> removed = new HashSet<>();
        final Map<String, Map<Long, UnityAssetGraph.UnityObject>> importedCache = new LinkedHashMap<>();
        int values, instances, modifications, identities;

        Resolver(UnityAssetGraph graph, ImportedObjects imported, Limits limits, BooleanSupplier cancelled) {
            this.graph = Objects.requireNonNull(graph); this.imported = Objects.requireNonNull(imported);
            this.limits = Objects.requireNonNull(limits); this.cancelled = Objects.requireNonNull(cancelled);
        }

        void check() throws IOException {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Unity Prefab resolution cancelled");
        }

        Scope expand(String guid, String path, Set<String> ancestors) throws IOException {
            check();
            if (ancestors.size() >= limits.maxDepth()) throw error(path, "Prefab nesting depth exceeded");
            if (!ancestors.add(guid)) throw error(path, "Cyclic Prefab source " + guid);
            if (++instances > limits.maxInstances()) throw error(path, "Prefab instance limit exceeded");
            var asset = graph.entries().get(guid);
            if (asset == null) throw error(path, "Missing Prefab/model source " + guid);
            Map<Long, UnityAssetGraph.UnityObject> source;
            if (asset.encoding() == UnityAssetGraph.Encoding.UNITY_YAML) source = asset.objects();
            else if (asset.kind() == UnityAssetGraph.Kind.MODEL) {
                source = importedCache.get(guid);
                if (source == null) {
                    source = imported.load(asset, cancelled);
                    if (source == null || source.isEmpty()) throw error(path, "Imported model returned no Unity objects: " + asset.entry().assetPath());
                    if (source.size() > limits.maxObjects()) throw error(path, "Imported model object limit exceeded");
                    source = Collections.unmodifiableMap(new LinkedHashMap<>(source));
                    importedCache.put(guid, source);
                }
            } else throw error(path, "Unsupported Prefab encoding: " + asset.entry().assetPath());
            var scope = new Scope(guid, path, source);
            for (var entry : source.entrySet()) {
                check();
                var object = entry.getValue();
                if (entry.getKey().longValue() != object.fileId()) throw error(path, "Imported object key/fileID mismatch");
                if (object.fileId() == 0) throw error(path, "Object uses reserved null fileID");
                if (object.classId() == 1001 || object.stripped()) continue;
                if (++identities > limits.maxObjects()) throw error(path, "Expanded object limit exceeded");
                var id = new ObjectId(path, guid, object.fileId());
                var fields = cloneFields(object.fields(), scope, 0);
                objects.put(id, new MutableObject(id, object, fields));
                scope.local.put(object.fileId(), id);
            }
            for (var object : source.values()) if (object.classId() == 1001) {
                var reference = rawReference(object.fields().get("m_SourcePrefab"), scope.guid, path);
                if (reference.fileId == 0 || reference.guid.equals(scope.guid)) throw error(path, "Invalid Prefab source for instance " + object.fileId());
                Scope child = expand(reference.guid, path + "/" + object.fileId(), new LinkedHashSet<>(ancestors));
                scope.children.put(object.fileId(), child);
                scope.operations.add(new Operation(object, child));
            }
            return scope;
        }

        Map<String, Object> cloneFields(Map<String, Object> source, Scope scope, int depth) throws IOException {
            var result = new LinkedHashMap<String, Object>();
            for (var entry : source.entrySet()) if (!BOOKKEEPING.contains(entry.getKey()))
                result.put(entry.getKey(), cloneValue(entry.getValue(), scope, depth + 1));
            return result;
        }

        Object cloneValue(Object value, Scope scope, int depth) throws IOException {
            check();
            if (++values > limits.maxValues() || depth > limits.maxDepth()) throw error(scope.path, "Prefab value/depth limit exceeded");
            if (value instanceof Map<?, ?> map) {
                if (map.containsKey("fileID")) return pending(map, scope);
                var result = new LinkedHashMap<String, Object>();
                for (var entry : map.entrySet()) result.put(String.valueOf(entry.getKey()), cloneValue(entry.getValue(), scope, depth + 1));
                return result;
            }
            if (value instanceof List<?> list) {
                if (list.size() > limits.maxArraySize()) throw error(scope.path, "Prefab array limit exceeded");
                var result = new ArrayList<Object>(list.size());
                for (Object item : list) result.add(cloneValue(item, scope, depth + 1));
                return result;
            }
            return value;
        }

        Pending pending(Map<?, ?> map, Scope scope) throws IOException {
            RawReference ref = rawReference(map, scope.guid, scope.path);
            return new Pending(scope, ref.guid, ref.fileId, ref.type);
        }

        void aliases(Scope scope) throws IOException {
            for (Scope child : scope.children.values()) aliases(child);
            for (var object : scope.source.values()) if (object.stripped()) {
                check();
                var instance = rawReference(object.fields().get("m_PrefabInstance"), scope.guid, scope.path);
                Scope child = scope.children.get(instance.fileId);
                if (child == null) throw error(scope.path, "Stripped object " + object.fileId() + " has no owning PrefabInstance");
                var original = rawReference(object.fields().get("m_CorrespondingSourceObject"), child.guid, scope.path);
                ObjectId id = sourceObject(child, new UnityAssetGraph.ObjectKey(original.guid, original.fileId));
                MutableObject target = objects.get(id);
                if (target == null || target.classId != object.classId()) throw error(scope.path, "Stripped class mismatch for " + object.fileId());
                if (++identities > limits.maxObjects()) throw error(scope.path, "Expanded object/alias limit exceeded");
                scope.local.put(object.fileId(), id);
            }
        }

        ObjectId sourceObject(Scope scope, UnityAssetGraph.ObjectKey key) throws IOException {
            check();
            if (scope.guid.equals(key.guid()) && scope.local.containsKey(key.fileId())) return scope.local.get(key.fileId());
            var matches = new LinkedHashSet<ObjectId>();
            collectSource(scope, key, matches);
            if (matches.size() != 1) throw error(scope.path, (matches.isEmpty() ? "Unresolved" : "Ambiguous") + " source object " + key.guid() + ":" + key.fileId());
            return matches.iterator().next();
        }

        void collectSource(Scope scope, UnityAssetGraph.ObjectKey key, Set<ObjectId> matches) throws IOException {
            check();
            Set<ObjectId> cached = scope.referenceCache.get(key);
            if (cached == null) {
                var resolved = new LinkedHashSet<ObjectId>();
                if (scope.guid.equals(key.guid()) && scope.local.containsKey(key.fileId())) resolved.add(scope.local.get(key.fileId()));
                for (Scope child : scope.children.values()) collectSource(child, key, resolved);
                cached = Set.copyOf(resolved);
                scope.referenceCache.put(key, cached);
            }
            matches.addAll(cached);
        }

        void apply(Scope scope) throws IOException {
            for (Scope child : scope.children.values()) apply(child);
            for (Operation operation : scope.operations) {
                check();
                String context = scope.path + " instance " + operation.instance.fileId();
                Map<String, Object> changes = map(operation.instance.fields().get("m_Modification"), context);
                for (Object raw : list(changes.get("m_Modifications"), context)) {
                    check();
                    if (++modifications > limits.maxModifications()) throw error(context, "Prefab modification limit exceeded");
                    Map<String, Object> change = map(raw, context);
                    var target = rawReference(change.get("target"), operation.child.guid, context);
                    ObjectId id = sourceObject(operation.child, new UnityAssetGraph.ObjectKey(target.guid, target.fileId));
                    String property = text(change.get("propertyPath"));
                    modify(objects.get(id), property, change, scope);
                }
                for (Object raw : list(changes.get("m_RemovedComponents"), context)) { operation(context); remove(raw, operation.child, false); }
                for (Object raw : list(changes.get("m_RemovedGameObjects"), context)) { operation(context); remove(raw, operation.child, true); }
                for (Object raw : list(changes.get("m_AddedGameObjects"), context)) { operation(context); add(raw, operation.child, scope, false); }
                for (Object raw : list(changes.get("m_AddedComponents"), context)) { operation(context); add(raw, operation.child, scope, true); }
                if (changes.containsKey("m_TransformParent")) {
                    Pending parent = pending(map(changes.get("m_TransformParent"), context), scope);
                    for (MutableObject root : rootTransforms(operation.child)) root.fields.put("m_Father", parent);
                }
            }
        }

        void operation(String context) throws IOException {
            check();
            if (++modifications > limits.maxModifications()) throw error(context, "Prefab modification limit exceeded");
        }

        void modify(MutableObject object, String property, Map<String, Object> change, Scope owner) throws IOException {
            String context = object.id + " property " + property;
            if (property.isEmpty() || property.length() > 4096) throw error(context, "Invalid Prefab property path");
            String[] parts = property.split("\\.", -1);
            if (parts.length > limits.maxDepth()) throw error(context, "Property path depth exceeded");
            Object current = object.fields;
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                if (part.equals("Array")) {
                    if (!(current instanceof List<?> rawList) || ++i >= parts.length) throw error(context, "Array path does not target an array");
                    @SuppressWarnings("unchecked") var array = (List<Object>) rawList;
                    String index = parts[i];
                    if (index.equals("size")) {
                        if (i != parts.length - 1) throw error(context, "Array.size must terminate the path");
                        resize(array, integer(change.get("value"), context), context);
                        return;
                    }
                    if (!index.startsWith("data[") || !index.endsWith("]")) throw error(context, "Unsupported array property " + index);
                    int n = integer(index.substring(5, index.length() - 1), context);
                    if (n < 0 || n >= limits.maxArraySize()) throw error(context, "Array index outside limit");
                    if (array.size() <= n) resize(array, n + 1, context);
                    if (i == parts.length - 1) { array.set(n, overrideValue(array.get(n), change, owner)); return; }
                    Object next = array.get(n);
                    if (next == null) { next = new LinkedHashMap<String, Object>(); array.set(n, next); }
                    current = next;
                } else {
                    if (part.isEmpty() || !(current instanceof Map<?, ?> rawMap)) throw error(context, "Invalid structured property path");
                    @SuppressWarnings("unchecked") var fields = (Map<String, Object>) rawMap;
                    if (BOOKKEEPING.contains(part)) throw error(context, "Cannot override Prefab identity bookkeeping");
                    if (i == parts.length - 1) { fields.put(part, overrideValue(fields.get(part), change, owner)); return; }
                    Object next = fields.get(part);
                    if (next == null) {
                        next = parts[i + 1].equals("Array") ? new ArrayList<>() : new LinkedHashMap<String, Object>();
                        fields.put(part, next);
                        if (++values > limits.maxValues()) throw error(context, "Prefab value limit exceeded");
                    }
                    current = next;
                }
            }
        }

        Object overrideValue(Object previous, Map<String, Object> change, Scope owner) throws IOException {
            Object raw = change.get("objectReference");
            if (raw instanceof Map<?, ?> ref) {
                Pending reference = pending(ref, owner);
                if (previous instanceof Pending || previous instanceof Reference || reference.fileId != 0
                        || previous == null && text(change.get("value")).isEmpty()) return reference;
            }
            return cloneValue(change.getOrDefault("value", ""), owner, 0);
        }

        void resize(List<Object> array, int size, String context) throws IOException {
            if (size < 0 || size > limits.maxArraySize()) throw error(context, "Array size outside limit");
            if (array.size() < size && (values += size - array.size()) > limits.maxValues()) throw error(context, "Prefab value limit exceeded");
            while (array.size() > size) array.remove(array.size() - 1);
            while (array.size() < size) array.add(null);
        }

        void remove(Object value, Scope source, boolean gameObject) throws IOException {
            RawReference ref = rawReference(value, source.guid, source.path);
            ObjectId id = sourceObject(source, new UnityAssetGraph.ObjectKey(ref.guid, ref.fileId));
            MutableObject object = objects.get(id);
            if (gameObject && object.classId != 1) throw error(source.path, "Removed GameObject points to class " + object.classId);
            if (!gameObject && object.classId == 1) throw error(source.path, "Removed component points to a GameObject");
            if (!gameObject && transform(object)) throw error(source.path, "Removing a required Transform component is unsupported");
            removed.add(id);
        }

        void add(Object value, Scope targetScope, Scope owner, boolean component) throws IOException {
            Map<String, Object> addition = map(value, owner.path);
            RawReference rawTarget = rawReference(addition.get("targetCorrespondingSourceObject"), targetScope.guid, owner.path);
            ObjectId targetId = sourceObject(targetScope, new UnityAssetGraph.ObjectKey(rawTarget.guid, rawTarget.fileId));
            MutableObject target = objects.get(targetId);
            Reference added = reference(pending(map(addition.get("addedObject"), owner.path), owner));
            MutableObject object = objects.get(added.target);
            if (object == null) throw error(owner.path, "Added object is not available locally");
            int index = addition.containsKey("insertIndex") ? integer(addition.get("insertIndex"), owner.path) : -1;
            if (component) {
                if (target.classId != 1 || object.classId == 1) throw error(owner.path, "Added component has incompatible target");
                object.fields.put("m_GameObject", direct(targetId));
                List<Object> components = mutableList(target.fields, "m_Component", owner.path);
                var entry = new LinkedHashMap<String, Object>(); entry.put("component", direct(object.id));
                insertUnique(components, entry, index, owner.path, object.id);
            } else {
                if (!transform(target)) throw error(owner.path, "Added GameObject target is not a Transform");
                MutableObject childTransform = transform(object) ? object : transformForGameObject(object.id);
                if (childTransform == null) throw error(owner.path, "Added GameObject has no Transform");
                childTransform.fields.put("m_Father", direct(target.id));
                insertUnique(mutableList(target.fields, "m_Children", owner.path), direct(childTransform.id), index, owner.path, childTransform.id);
            }
        }

        void insertUnique(List<Object> list, Object value, int index, String context, ObjectId id) throws IOException {
            for (int i = list.size() - 1; i >= 0; i--) {
                Object item = list.get(i);
                Object ref = item instanceof Map<?, ?> map ? map.get("component") : item;
                if (id.equals(ref(ref).target)) list.remove(i);
            }
            if (index == -1) index = list.size();
            if (index < 0 || index > list.size()) throw error(context, "Added object insertion index is invalid");
            if (list.size() >= limits.maxArraySize()) throw error(context, "Added object array limit exceeded");
            list.add(index, value);
        }

        Reference direct(ObjectId id) { return new Reference(id, id.guid(), id.fileId(), null); }

        List<MutableObject> rootTransforms(Scope scope) throws IOException {
            var roots = new ArrayList<MutableObject>();
            for (MutableObject object : objects.values()) if (object.id.instancePath().startsWith(scope.path + "/") || object.id.instancePath().equals(scope.path)) {
                if (transform(object) && !removed.contains(object.id) && ref(object.fields.get("m_Father")).isNull()) roots.add(object);
            }
            return roots;
        }

        MutableObject transformForGameObject(ObjectId id) throws IOException {
            MutableObject found = null;
            for (MutableObject object : objects.values()) if (transform(object) && id.equals(ref(object.fields.get("m_GameObject")).target)) {
                if (found != null) throw error(id.toString(), "GameObject has multiple Transforms");
                found = object;
            }
            return found;
        }

        Reference ref(Object value) throws IOException {
            if (value == null) return new Reference(null, "", 0, null);
            if (value instanceof Pending pending) return reference(pending);
            if (value instanceof Reference reference) return reference;
            throw error("reference", "Expected object reference");
        }

        Reference reference(Pending pending) throws IOException {
            if (pending.fileId == 0) return new Reference(null, pending.guid, 0, pending.type);
            ObjectId target = null;
            if (pending.guid.equals(pending.origin.guid)) {
                target = pending.origin.local.get(pending.fileId);
                if (target == null) throw error(pending.origin.path, "Unresolved local object " + pending.fileId);
            } else {
                var matches = new LinkedHashSet<ObjectId>();
                collectSource(pending.origin, new UnityAssetGraph.ObjectKey(pending.guid, pending.fileId), matches);
                if (matches.size() > 1) throw error(pending.origin.path, "Ambiguous external object reference " + pending.guid + ":" + pending.fileId);
                if (matches.size() == 1) target = matches.iterator().next();
            }
            return new Reference(target, pending.guid, pending.fileId, pending.type);
        }

        Result finish(Scope scope, long rootFileId) throws IOException {
            check();
            boolean changed;
            do {
                changed = false;
                for (MutableObject object : objects.values()) if (!removed.contains(object.id)) {
                    Reference game = ref(object.fields.get("m_GameObject"));
                    Reference father = transform(object) ? ref(object.fields.get("m_Father")) : null;
                    if (game.target != null && removed.contains(game.target) || father != null && father.target != null && removed.contains(father.target))
                        changed |= removed.add(object.id);
                    if (transform(object) && removed.contains(object.id) && game.target != null) changed |= removed.add(game.target);
                }
                check();
            } while (changed);

            var children = new LinkedHashMap<ObjectId, List<ObjectId>>();
            var transforms = new LinkedHashMap<ObjectId, ObjectId>();
            var components = new LinkedHashMap<ObjectId, List<ObjectId>>();
            for (MutableObject object : objects.values()) if (!removed.contains(object.id) && object.fields.containsKey("m_GameObject")) {
                Reference game = ref(object.fields.get("m_GameObject"));
                if (game.target == null || objects.get(game.target).classId != 1) throw error(object.id.toString(), "Component has no valid GameObject");
                components.computeIfAbsent(game.target, ignored -> new ArrayList<>()).add(object.id);
            }
            for (MutableObject object : objects.values()) if (transform(object) && !removed.contains(object.id)) {
                Reference game = ref(object.fields.get("m_GameObject"));
                if (game.target == null || objects.get(game.target).classId != 1) throw error(object.id.toString(), "Transform has no valid GameObject");
                if (transforms.put(game.target, object.id) != null) throw error(object.id.toString(), "GameObject has multiple Transforms");
                Reference father = ref(object.fields.get("m_Father"));
                if (!father.isNull()) {
                    MutableObject parent = objects.get(father.target);
                    if (parent == null || !transform(parent)) throw error(object.id.toString(), "Transform parent is not available");
                    children.computeIfAbsent(parent.id, ignored -> new ArrayList<>()).add(object.id);
                }
            }
            validateHierarchy(transforms.values());
            ObjectId root = scope.local.get(rootFileId);
            if (root == null && scope.children.containsKey(rootFileId)) root = soleRoot(scope.children.get(rootFileId), transforms);
            if (root == null && (rootFileId == 0 || rootFileId == 100100000)) root = soleRoot(scope, transforms);
            if (root == null || removed.contains(root)) throw error(scope.path, "Selected root object is missing: " + rootFileId);
            if (transform(objects.get(root))) root = ref(objects.get(root).fields.get("m_GameObject")).target;
            if (objects.get(root).classId != 1) throw error(scope.path, "Selected root is not a GameObject");
            ObjectId rootTransform = transforms.get(root);
            if (rootTransform == null) throw error(scope.path, "Selected GameObject has no Transform");
            var selectedTransforms = new LinkedHashSet<ObjectId>();
            descendants(rootTransform, children, selectedTransforms, 0);
            var selectedGames = new HashSet<ObjectId>();
            for (ObjectId id : selectedTransforms) selectedGames.add(ref(objects.get(id).fields.get("m_GameObject")).target);
            var selected = new LinkedHashSet<ObjectId>();
            for (MutableObject object : objects.values()) if (!removed.contains(object.id)) {
                Reference game = ref(object.fields.get("m_GameObject"));
                if (selectedGames.contains(object.id) || selectedTransforms.contains(object.id) || game.target != null && selectedGames.contains(game.target)) selected.add(object.id);
            }
            var pending = new ArrayList<>(selected);
            for (int i = 0; i < pending.size(); i++) collectSubassets(objects.get(pending.get(i)).fields, selected, pending, 0);
            var result = new LinkedHashMap<ObjectId, EffectiveObject>();
            for (ObjectId id : selected) {
                MutableObject object = objects.get(id);
                var fields = normalizedMap(object.fields, selected, 0);
                if (object.classId == 1) {
                    var order = new ArrayList<Object>();
                    var remaining = new LinkedHashSet<>(components.getOrDefault(id, List.of()));
                    for (Object item : list(fields.get("m_Component"), id.toString())) {
                        Object component = item instanceof Map<?, ?> entry ? entry.get("component") : item;
                        Reference reference = ref(component);
                        if (remaining.remove(reference.target) && selected.contains(reference.target))
                            order.add(Map.of("component", reference));
                    }
                    for (ObjectId component : remaining) if (selected.contains(component)) order.add(Map.of("component", direct(component)));
                    fields.put("m_Component", order);
                }
                if (transform(object)) {
                    var order = new ArrayList<Object>();
                    var remaining = new LinkedHashSet<>(children.getOrDefault(id, List.of()));
                    for (Object item : list(fields.get("m_Children"), id.toString())) {
                        Reference child = ref(item);
                        if (remaining.remove(child.target) && selected.contains(child.target)) order.add(child);
                    }
                    for (ObjectId child : remaining) if (selected.contains(child)) order.add(direct(child));
                    fields.put("m_Children", order);
                    if (id.equals(rootTransform)) fields.put("m_Father", new Reference(null, "", 0, null));
                }
                result.put(id, new EffectiveObject(id, object.source, object.classId, object.type, fields));
            }
            var locals = new LinkedHashMap<Long, ObjectId>();
            scope.local.forEach((id, target) -> { if (result.containsKey(target)) locals.put(id, target); });
            return new Result(root, result, locals);
        }

        void validateHierarchy(Iterable<ObjectId> transformIds) throws IOException {
            for (ObjectId id : transformIds) {
                var seen = new HashSet<ObjectId>();
                for (ObjectId current = id; current != null;) {
                    check();
                    if (!seen.add(current)) throw error(id.toString(), "Cyclic Transform hierarchy");
                    if (seen.size() > limits.maxDepth()) throw error(id.toString(), "Transform hierarchy depth exceeded");
                    current = ref(objects.get(current).fields.get("m_Father")).target;
                }
            }
        }

        ObjectId soleRoot(Scope scope, Map<ObjectId, ObjectId> transforms) throws IOException {
            var roots = rootTransforms(scope);
            if (roots.size() != 1) throw error(scope.path, "Expected one root Transform, found " + roots.size());
            ObjectId game = ref(roots.get(0).fields.get("m_GameObject")).target;
            return transforms.containsKey(game) ? game : null;
        }

        void descendants(ObjectId id, Map<ObjectId, List<ObjectId>> children, Set<ObjectId> selected, int depth) throws IOException {
            check();
            if (depth > limits.maxDepth()) throw error(id.toString(), "Selected hierarchy depth exceeded");
            if (!selected.add(id)) throw error(id.toString(), "Cyclic selected hierarchy");
            for (ObjectId child : children.getOrDefault(id, List.of())) descendants(child, children, selected, depth + 1);
        }

        void collectSubassets(Object value, Set<ObjectId> selected, List<ObjectId> pending, int depth) throws IOException {
            check();
            if (depth > limits.maxDepth()) throw error("subassets", "Reference depth exceeded");
            if (value instanceof Pending || value instanceof Reference) {
                ObjectId id = ref(value).target;
                MutableObject target = objects.get(id);
                if (target != null && !removed.contains(id) && target.classId != 1 && !transform(target)
                        && !target.fields.containsKey("m_GameObject") && selected.add(id)) pending.add(id);
            } else if (value instanceof Map<?, ?> map) {
                for (Object item : map.values()) collectSubassets(item, selected, pending, depth + 1);
            } else if (value instanceof List<?> list) {
                for (Object item : list) collectSubassets(item, selected, pending, depth + 1);
            }
        }

        Map<String, Object> normalizedMap(Map<String, Object> map, Set<ObjectId> selected, int depth) throws IOException {
            var result = new LinkedHashMap<String, Object>();
            for (var entry : map.entrySet()) result.put(entry.getKey(), normalize(entry.getValue(), selected, depth + 1));
            return result;
        }

        Object normalize(Object value, Set<ObjectId> selected, int depth) throws IOException {
            check();
            if (depth > limits.maxDepth()) throw error("normalize", "Reference depth exceeded");
            if (value instanceof Pending || value instanceof Reference) {
                Reference ref = ref(value);
                if (ref.target != null && removed.contains(ref.target)) return new Reference(null, ref.guid, 0, ref.type);
                if (ref.target != null && !selected.contains(ref.target)) return new Reference(null, ref.guid, ref.fileId, ref.type);
                return ref;
            }
            if (value instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked") var fields = (Map<String, Object>) map;
                return normalizedMap(fields, selected, depth);
            }
            if (value instanceof List<?> list) {
                var result = new ArrayList<Object>(list.size());
                for (Object item : list) result.add(normalize(item, selected, depth + 1));
                return result;
            }
            return value;
        }
    }

    private record RawReference(String guid, long fileId, Integer type) {}

    private static RawReference rawReference(Object value, String defaultGuid, String context) throws IOException {
        Map<String, Object> fields = map(value, context);
        if (!fields.containsKey("fileID")) throw error(context, "Object reference has no fileID");
        long id;
        try { id = Long.parseLong(text(fields.get("fileID"))); }
        catch (NumberFormatException error) { throw error(context, "Invalid signed 64-bit fileID"); }
        String guid = fields.containsKey("guid") ? text(fields.get("guid")).toLowerCase(Locale.ROOT) : defaultGuid;
        if (!guid.matches("[0-9a-f]{32}")) throw error(context, "Invalid reference GUID " + guid);
        return new RawReference(guid, id, fields.containsKey("type") ? integer(fields.get("type"), context) : null);
    }

    private static boolean transform(MutableObject object) { return object != null && (object.classId == 4 || object.classId == 224); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value, String context) throws IOException {
        if (!(value instanceof Map<?, ?>)) throw error(context, "Expected serialized object map");
        return (Map<String, Object>) value;
    }

    private static List<?> list(Object value, String context) throws IOException {
        if (value == null) return List.of();
        if (!(value instanceof List<?> list)) throw error(context, "Expected serialized array");
        return list;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> mutableList(Map<String, Object> fields, String key, String context) throws IOException {
        Object value = fields.computeIfAbsent(key, ignored -> new ArrayList<>());
        if (!(value instanceof List<?>)) throw error(context, "Expected array " + key);
        return (List<Object>) value;
    }

    private static int integer(Object value, String context) throws IOException {
        try { return Integer.parseInt(text(value)); }
        catch (NumberFormatException error) { throw error(context, "Invalid integer " + value); }
    }

    private static String text(Object value) { return value == null ? "" : String.valueOf(value); }
    private static IOException error(String context, String message) { return new IOException("Unity Prefab [" + context + "]: " + message); }

    private static Map<String, Object> immutableMap(Map<String, Object> source) {
        var result = new LinkedHashMap<String, Object>();
        source.forEach((key, value) -> result.put(key, immutable(value)));
        return Collections.unmodifiableMap(result);
    }

    private static Object immutable(Object value) {
        if (value instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked") var fields = (Map<String, Object>) map;
            return immutableMap(fields);
        }
        if (value instanceof List<?> list) {
            var result = new ArrayList<Object>(list.size());
            for (Object item : list) result.add(immutable(item));
            return Collections.unmodifiableList(result);
        }
        return value;
    }
}
