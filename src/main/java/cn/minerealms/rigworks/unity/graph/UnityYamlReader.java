package cn.minerealms.rigworks.unity.graph;

import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.api.LoadSettings;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.api.lowlevel.Compose;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.api.lowlevel.Parse;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.events.CollectionStartEvent;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.events.Event;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.events.NodeEvent;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.events.ScalarEvent;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.nodes.MappingNode;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.nodes.Node;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.nodes.ScalarNode;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.nodes.SequenceNode;
import cn.minerealms.rigworks.internal.snakeyaml.engine.v2.schema.FailsafeSchema;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Reads Unity document envelopes and composes only scalar/list/map YAML data. */
final class UnityYamlReader {
    private static final Pattern HEADER = Pattern.compile("^---\\s+!u!(\\d+)\\s+&(-?\\d+)(?:\\s+(stripped))?\\s*$");
    private static final Set<String> SAFE_TAGS = Set.of("tag:yaml.org,2002:map", "tag:yaml.org,2002:seq",
            "tag:yaml.org,2002:str", "tag:yaml.org,2002:int", "tag:yaml.org,2002:float",
            "tag:yaml.org,2002:bool", "tag:yaml.org,2002:null");

    record Document(long classId, long fileId, boolean stripped, String type, Map<String, Object> fields) {}

    static final class LimitException extends IOException {
        LimitException(String message) { super(message); }
    }

    static final class Budget {
        final UnityAssetGraph.Limits limits;
        final BooleanSupplier cancelled;
        long bytes, referenceCharacters;
        int documents, nodes, references;

        Budget(UnityAssetGraph.Limits limits, BooleanSupplier cancelled) {
            this.limits = limits;
            this.cancelled = cancelled;
        }

        void check() throws InterruptedIOException {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("Unity asset analysis cancelled");
        }

        void document() throws IOException {
            check();
            if (++documents > limits.maxDocuments()) throw new LimitException("Unity YAML document budget exceeded");
        }

        void reference(String path) throws IOException {
            if (++references > limits.maxReferences()) throw new LimitException("Unity reference budget exceeded");
            referenceCharacters += path.length();
            if (referenceCharacters > limits.maxTotalBytes()) throw new LimitException("Unity reference path budget exceeded");
        }
    }

    private UnityYamlReader() {}

    static String read(Path file, Budget budget) throws IOException {
        budget.check();
        long size = Files.size(file);
        if (size > budget.limits.maxFileBytes()) throw new LimitException("Unity YAML file exceeds byte budget: " + file.getFileName());
        budget.bytes += size;
        if (budget.bytes > budget.limits.maxTotalBytes()) throw new LimitException("Unity YAML total byte budget exceeded");
        byte[] bytes;
        try (var input = Files.newInputStream(file)) {
            bytes = input.readNBytes(budget.limits.maxFileBytes() + 1);
        }
        if (bytes.length > budget.limits.maxFileBytes()) throw new LimitException("Unity YAML file grew beyond byte budget");
        if (bytes.length > size) {
            budget.bytes += bytes.length - size;
            if (budget.bytes > budget.limits.maxTotalBytes()) throw new LimitException("Unity YAML total byte budget exceeded");
        }
        try {
            String value = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            return value.startsWith("\ufeff") ? value.substring(1) : value;
        } catch (CharacterCodingException error) {
            throw new IOException("Unity YAML is not valid UTF-8: " + file.getFileName(), error);
        }
    }

    static List<Document> documents(String source, String text, Budget budget) throws IOException {
        var documents = new ArrayList<Document>();
        var body = new StringBuilder();
        Long classId = null, fileId = null;
        boolean stripped = false;
        try (var lines = new BufferedReader(new StringReader(text))) {
            String line;
            while ((line = lines.readLine()) != null) {
                budget.check();
                if (line.startsWith("%YAML ") || line.equals("%TAG !u! tag:unity3d.com,2011:")) continue;
                if (line.startsWith("%")) throw new IOException("Unsupported YAML directive in " + source);
                if (line.startsWith("---")) {
                    var header = HEADER.matcher(line);
                    if (!header.matches()) throw new IOException("Invalid Unity YAML document header in " + source + ": " + line);
                    if (classId != null) documents.add(document(source, classId, fileId, stripped, body.toString(), budget));
                    else if (!body.toString().isBlank()) throw new IOException("Content before Unity YAML document header in " + source);
                    classId = number(header.group(1), "class ID", source);
                    fileId = number(header.group(2), "fileID", source);
                    stripped = header.group(3) != null;
                    body.setLength(0);
                } else body.append(line).append('\n');
            }
        }
        if (classId != null) documents.add(document(source, classId, fileId, stripped, body.toString(), budget));
        else if (!body.toString().isBlank()) throw new IOException("Unity serialized asset has no object headers: " + source);
        if (documents.isEmpty()) throw new IOException("Unity serialized asset has no objects: " + source);
        return List.copyOf(documents);
    }

    static Map<String, Object> metadata(String source, String text, Budget budget) throws IOException {
        budget.document();
        return mapping(source, text, budget);
    }

    private static Document document(String source, long classId, long fileId, boolean stripped, String body, Budget budget) throws IOException {
        budget.document();
        Map<String, Object> root = mapping(source + "#" + fileId, body, budget);
        if (root.size() != 1) throw new IOException("Unity object must have one class mapping in " + source + "#" + fileId);
        var item = root.entrySet().iterator().next();
        if (!(item.getValue() instanceof Map<?, ?> fields))
            throw new IOException("Unity object fields are not a map in " + source + "#" + fileId);
        @SuppressWarnings("unchecked") var typed = (Map<String, Object>) fields;
        return new Document(classId, fileId, stripped, item.getKey(), typed);
    }

    private static Map<String, Object> mapping(String source, String text, Budget budget) throws IOException {
        var settings = LoadSettings.builder().setLabel(source).setSchema(new FailsafeSchema())
                .setCodePointLimit(budget.limits.maxFileBytes()).setMaxAliasesForCollections(0)
                .setAllowDuplicateKeys(false).setAllowRecursiveKeys(false).build();
        try {
            int depth = 0;
            // Event validation precedes recursive composition so hostile nesting cannot overflow its stack.
            for (Event event : new Parse(settings).parseString(text)) {
                budget.check();
                if (++budget.nodes > budget.limits.maxNodes()) throw new LimitException("Unity YAML node budget exceeded in " + source);
                if (event.getEventId() == Event.ID.Alias) throw new IOException("YAML aliases are not allowed in " + source);
                if (event instanceof NodeEvent node && node.getAnchor().isPresent())
                    throw new IOException("YAML data anchors are not allowed in " + source);
                if (event instanceof ScalarEvent scalar && scalar.getTag().isPresent()) checkTag(scalar.getTag().get(), source);
                if (event instanceof CollectionStartEvent collection) {
                    if (collection.getTag().isPresent()) checkTag(collection.getTag().get(), source);
                    if (++depth > budget.limits.maxDepth()) throw new LimitException("Unity YAML depth budget exceeded in " + source);
                } else if (event.getEventId() == Event.ID.MappingEnd || event.getEventId() == Event.ID.SequenceEnd) depth--;
            }
            Node node = new Compose(settings).composeString(text).orElseThrow(() -> new IOException("Empty Unity YAML in " + source));
            Object value = value(node, source, budget, 0);
            if (!(value instanceof Map<?, ?> map)) throw new IOException("Unity YAML root is not a map in " + source);
            @SuppressWarnings("unchecked") var typed = (Map<String, Object>) map;
            return typed;
        } catch (IOException error) { throw error; }
        catch (RuntimeException error) { throw new IOException("Cannot parse Unity YAML " + source + ": " + error.getMessage(), error); }
    }

    private static void checkTag(String tag, String source) throws IOException {
        if (!SAFE_TAGS.contains(tag)) throw new IOException("Unsupported YAML tag in " + source + ": " + tag);
    }

    private static Object value(Node node, String source, Budget budget, int depth) throws IOException {
        budget.check();
        if (depth > budget.limits.maxDepth()) throw new LimitException("Unity YAML depth budget exceeded in " + source);
        checkTag(node.getTag().getValue(), source);
        if (node instanceof ScalarNode scalar) return scalar.getValue();
        if (node instanceof SequenceNode sequence) {
            var values = new ArrayList<Object>(sequence.getValue().size());
            for (Node child : sequence.getValue()) values.add(value(child, source, budget, depth + 1));
            return List.copyOf(values);
        }
        if (node instanceof MappingNode mapping) {
            var values = new LinkedHashMap<String, Object>();
            for (var tuple : mapping.getValue()) {
                if (!(tuple.getKeyNode() instanceof ScalarNode key)) throw new IOException("Non-scalar Unity YAML key in " + source);
                checkTag(key.getTag().getValue(), source);
                if (key.getValue().length() > 1024) throw new LimitException("Unity YAML key length budget exceeded in " + source);
                if (values.containsKey(key.getValue())) throw new IOException("Duplicate Unity YAML key in " + source + ": " + key.getValue());
                values.put(key.getValue(), value(tuple.getValueNode(), source, budget, depth + 1));
            }
            return Collections.unmodifiableMap(values);
        }
        throw new IOException("Unsupported Unity YAML node in " + source);
    }

    static long number(String value, String description, String source) throws IOException {
        try { return Long.parseLong(value); }
        catch (NumberFormatException error) { throw new IOException("Invalid signed 64-bit " + description + " in " + source + ": " + value, error); }
    }
}
