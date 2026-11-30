package cn.minerealms.rigworks.unity.model;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Bounded FBX identity metadata only; geometry, compression and animation remain Assimp's responsibility. */
public final class FbxModelMetadata {
    public record Object(long id, String type, String name, String kind, double deformPercent) {}
    public record Connection(long source, long target) {}
    public record Index(Map<Long, Object> objects, List<Connection> connections, Map<String, List<String>> morphNames,
                        Map<String, List<Double>> morphDefaults) {
        public Index {
            objects = Map.copyOf(objects); connections = List.copyOf(connections);
            morphNames = Map.copyOf(morphNames); morphDefaults = Map.copyOf(morphDefaults);
        }
    }
    private static final byte[] MAGIC = "Kaydara FBX Binary  \0\u001a\0".getBytes(StandardCharsets.US_ASCII);
    private FbxModelMetadata() {}

    public static Index read(Path file, BooleanSupplier cancelled) throws IOException {
        try (var reader = new Reader(file, cancelled)) { return reader.read(); }
    }

    private static final class Reader implements AutoCloseable {
        private final FileChannel input;
        private final BooleanSupplier cancelled;
        private final long size;
        private final ByteBuffer scalar = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        private boolean wide;
        private record Header(long end, long count, long propertyEnd, String name) {}

        Reader(Path file, BooleanSupplier cancelled) throws IOException {
            input = FileChannel.open(file, StandardOpenOption.READ); this.cancelled = cancelled; size = input.size();
            if (size < 27 || size > 1024L * 1024 * 1024) { input.close(); throw new IOException("FBX metadata source must be 27 bytes..1 GiB"); }
        }

        Index read() throws IOException {
            if (!java.util.Arrays.equals(bytes(23), MAGIC)) throw new IOException("Unity identity metadata requires binary FBX");
            long version = unsignedInt();
            if (version < 7000 || version > 7800) throw new IOException("Unsupported binary FBX identity metadata version " + version);
            wide = version >= 7500;
            var objects = new LinkedHashMap<Long, Object>(); var connections = new ArrayList<Connection>();
            while (input.position() < size) {
                check(); Header root = header(size); if (root == null) break;
                input.position(root.propertyEnd());
                if (root.name().equals("Objects") || root.name().equals("Connections")) {
                    while (input.position() < root.end() - (wide ? 25 : 13)) {
                        check(); Header child = header(root.end()); if (child == null) break;
                        if (root.name().equals("Objects") && List.of("Model", "Geometry", "Deformer").contains(child.name()) && child.count() >= 3) {
                            long id = integer(child.propertyEnd()); String name = string(child.propertyEnd()), kind = string(child.propertyEnd());
                            int suffix = name.indexOf('\0'); if (suffix >= 0) name = name.substring(0, suffix);
                            double deformPercent = 0;
                            if (kind.equals("BlendShapeChannel")) {
                                input.position(child.propertyEnd());
                                while (input.position() < child.end() - (wide ? 25 : 13)) {
                                    Header property = header(child.end()); if (property == null) break;
                                    if (property.name().equals("DeformPercent") && property.count() == 1) deformPercent = number(property.propertyEnd());
                                    input.position(property.end());
                                }
                            }
                            if (objects.size() >= 500_000 || objects.putIfAbsent(id, new Object(id, child.name(), name, kind, deformPercent)) != null)
                                throw new IOException("Duplicate or excessive FBX metadata objects");
                        } else if (root.name().equals("Connections") && child.name().equals("C") && child.count() >= 3) {
                            String kind = string(child.propertyEnd()); long source = integer(child.propertyEnd()), target = integer(child.propertyEnd());
                            if (kind.equals("OO")) {
                                if (connections.size() >= 2_000_000) throw new IOException("Excessive FBX identity connections");
                                connections.add(new Connection(source, target));
                            }
                        }
                        input.position(child.end());
                    }
                }
                input.position(root.end());
            }
            Morphs morphs = morphs(objects, connections);
            return new Index(objects, connections, morphs.names(), morphs.defaults());
        }

        Header header(long parentEnd) throws IOException {
            long end = wide ? positiveLong() : unsignedInt();
            if (end == 0) return null;
            long count = wide ? positiveLong() : unsignedInt(), length = wide ? positiveLong() : unsignedInt();
            int nameLength = unsignedByte(); String name = decode(bytes(nameLength)); long propertyEnd = input.position() + length;
            if (end <= input.position() || end > parentEnd || propertyEnd < input.position() || propertyEnd > end || count > 1_000_000)
                throw new IOException("Invalid FBX metadata node bounds");
            return new Header(end, count, propertyEnd, name);
        }

        long integer(long end) throws IOException {
            int kind = unsignedByte(); long value;
            if (kind == 'L') value = longValue(); else if (kind == 'I') value = (int) unsignedInt();
            else throw new IOException("Expected FBX source identity integer");
            if (input.position() > end) throw new IOException("FBX identity property exceeds node");
            return value;
        }

        String string(long end) throws IOException {
            if (unsignedByte() != 'S') throw new IOException("Expected FBX identity string");
            long length = unsignedInt();
            if (length > 1024 * 1024 || length > end - input.position()) throw new IOException("FBX identity string exceeds budget");
            return decode(bytes((int) length));
        }

        double number(long end) throws IOException {
            int kind = unsignedByte(); double value;
            if (kind == 'D') value = Double.longBitsToDouble(longValue());
            else if (kind == 'F') value = Float.intBitsToFloat((int) unsignedInt());
            else if (kind == 'I') value = (int) unsignedInt();
            else throw new IOException("Expected FBX Morph default number");
            if (!Double.isFinite(value) || input.position() > end) throw new IOException("Invalid FBX Morph default number");
            return value;
        }

        String decode(byte[] bytes) throws IOException { return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(); }
        long positiveLong() throws IOException { long value = longValue(); if (value < 0) throw new IOException("FBX offset exceeds signed range"); return value; }
        long longValue() throws IOException { scalar.clear().limit(8); fill(scalar); scalar.flip(); return scalar.getLong(); }
        long unsignedInt() throws IOException { scalar.clear().limit(4); fill(scalar); scalar.flip(); return Integer.toUnsignedLong(scalar.getInt()); }
        int unsignedByte() throws IOException { scalar.clear().limit(1); fill(scalar); scalar.flip(); return Byte.toUnsignedInt(scalar.get()); }
        byte[] bytes(int count) throws IOException { var bytes = ByteBuffer.allocate(count); fill(bytes); return bytes.array(); }
        void fill(ByteBuffer target) throws IOException { while (target.hasRemaining()) if (input.read(target) < 0) throw new EOFException("Truncated FBX identity metadata"); }
        void check() throws IOException { if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Unity FBX identity indexing cancelled"); }
        @Override public void close() throws IOException { input.close(); }
    }

    private record Morphs(Map<String, List<String>> names, Map<String, List<Double>> defaults) {}

    private static Morphs morphs(Map<Long, Object> objects, List<Connection> connections) throws IOException {
        var children = new HashMap<Long, List<Object>>(); var parents = new HashMap<Long, Long>();
        for (var connection : connections) {
            Object source = objects.get(connection.source()); if (source == null) continue;
            children.computeIfAbsent(connection.target(), ignored -> new ArrayList<>()).add(source);
            Object target = objects.get(connection.target());
            if (source.type().equals("Model") && (connection.target() == 0 || target != null && target.type().equals("Model"))) {
                Long previous = parents.putIfAbsent(source.id(), connection.target());
                if (previous != null && previous != connection.target()) throw new IOException("Ambiguous FBX Model parent: " + source.name());
            }
        }
        var result = new LinkedHashMap<String, List<String>>(); var defaults = new LinkedHashMap<String, List<Double>>();
        for (Object model : objects.values()) if (model.type().equals("Model")) {
            var names = new ArrayList<String>(); var weights = new ArrayList<Double>();
            for (Object geometry : children.getOrDefault(model.id(), List.of())) if (geometry.type().equals("Geometry") && geometry.kind().equals("Mesh"))
                for (Object blend : children.getOrDefault(geometry.id(), List.of())) if (blend.kind().equals("BlendShape"))
                    for (Object channel : children.getOrDefault(blend.id(), List.of())) if (channel.kind().equals("BlendShapeChannel")) {
                        names.add(channel.name()); weights.add(channel.deformPercent());
                    }
            if (names.isEmpty()) continue;
            var segments = new java.util.ArrayDeque<String>(); var seen = new java.util.HashSet<Long>();
            for (Object current = model; current != null && current.type().equals("Model"); current = objects.get(parents.get(current.id()))) {
                if (!seen.add(current.id()) || seen.size() > 128) throw new IOException("Cyclic or excessive FBX model ancestry");
                segments.addFirst(current.name());
            }
            String path = String.join("/", segments);
            if (new java.util.HashSet<>(names).size() != names.size() || result.putIfAbsent(path, List.copyOf(names)) != null)
                throw new IOException("Ambiguous FBX Morph source order: " + path);
            defaults.put(path, List.copyOf(weights));
        }
        return new Morphs(result, defaults);
    }
}
