package cn.minerealms.rigworks.unity.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FbxModelMetadataTest {
    @TempDir Path directory;
    private int nextFile;

    @Test void sourceConnectionOrderAndDefaultsSurviveIndependentObjectDeclarationOrder() throws Exception {
        for (int version : new int[]{7400, 7500}) {
            Path file = write(version,
                    node("Objects", List.of(),
                            object("Model", 1, "Avatar", "Null"), object("Model", 2, "Body", "Mesh"),
                            object("Geometry", 3, "Body", "Mesh"), object("Deformer", 4, "Blend", "BlendShape"),
                            object("Deformer", 5, "Smile", "BlendShapeChannel", node("DeformPercent", List.of(36.0))),
                            object("Deformer", 6, "Blink", "BlendShapeChannel", node("DeformPercent", List.of(0.5)))),
                    node("Connections", List.of(), connection(1, 0), connection(2, 1), connection(3, 2),
                            connection(4, 3), connection(6, 4), connection(5, 4)));
            var index = FbxModelMetadata.read(file, () -> false);
            assertEquals(List.of("Blink", "Smile"), index.morphNames().get("Avatar/Body"));
            assertEquals(List.of(0.5, 36.0), index.morphDefaults().get("Avatar/Body"));
            assertEquals(6, index.objects().size());
        }
    }

    @Test void corruptOffsetsAndParentCyclesFailWithDiagnostics() throws Exception {
        Path badOffset = write(7400, node("Objects", List.of(), object("Model", 1, "Body", "Mesh")));
        byte[] bytes = Files.readAllBytes(badOffset);
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(27, bytes.length + 100);
        Files.write(badOffset, bytes);
        assertTrue(assertThrows(IOException.class, () -> FbxModelMetadata.read(badOffset, () -> false)).getMessage().contains("bounds"));

        Path cycle = write(7500, node("Objects", List.of(), object("Model", 1, "Body", "Mesh"),
                        object("Model", 2, "Parent", "Null"), object("Geometry", 3, "Body", "Mesh"),
                        object("Deformer", 4, "Blend", "BlendShape"), object("Deformer", 5, "Blink", "BlendShapeChannel")),
                node("Connections", List.of(), connection(1, 2), connection(2, 1), connection(3, 1), connection(4, 3), connection(5, 4)));
        assertTrue(assertThrows(IOException.class, () -> FbxModelMetadata.read(cycle, () -> false)).getMessage().contains("ancestry"));
    }

    @Test void cancellationStopsIndexingWithoutParsingSourcePayload() throws Exception {
        Path file = write(7500, node("Objects", List.of(), object("Geometry", 1, "Body", "Mesh")));
        assertThrows(InterruptedIOException.class, () -> FbxModelMetadata.read(file, () -> true));
    }

    private record Node(String name, List<java.lang.Object> properties, List<Node> children) {}
    private static Node node(String name, List<java.lang.Object> properties, Node... children) {
        return new Node(name, properties, List.of(children));
    }
    private static Node object(String type, long id, String name, String kind, Node... children) {
        return node(type, List.of(id, name + "\0\1" + type, kind), children);
    }
    private static Node connection(long source, long target) { return node("C", List.of("OO", source, target)); }

    private Path write(int version, Node... nodes) throws IOException {
        var output = new ByteArrayOutputStream();
        output.write("Kaydara FBX Binary  \0\032\0".getBytes(StandardCharsets.US_ASCII));
        output.write(le(version, 4));
        for (Node node : nodes) output.write(encode(node, output.size(), version >= 7500));
        output.write(new byte[version >= 7500 ? 25 : 13]);
        Path file = directory.resolve("source-" + version + "-" + nextFile++ + ".fbx");
        Files.write(file, output.toByteArray()); return file;
    }

    private static byte[] encode(Node node, long offset, boolean wide) throws IOException {
        var properties = new ByteArrayOutputStream();
        for (java.lang.Object value : node.properties()) {
            if (value instanceof Long number) { properties.write('L'); properties.write(le(number, 8)); }
            else if (value instanceof Double number) { properties.write('D'); properties.write(le(Double.doubleToRawLongBits(number), 8)); }
            else { byte[] text = value.toString().getBytes(StandardCharsets.UTF_8); properties.write('S'); properties.write(le(text.length, 4)); properties.write(text); }
        }
        byte[] name = node.name().getBytes(StandardCharsets.UTF_8);
        int header = wide ? 25 : 13;
        long position = offset + header + name.length + properties.size();
        var children = new ByteArrayOutputStream();
        for (Node child : node.children()) { byte[] encoded = encode(child, position, wide); children.write(encoded); position += encoded.length; }
        if (!node.children().isEmpty()) { children.write(new byte[header]); position += header; }
        var output = new ByteArrayOutputStream(); int width = wide ? 8 : 4;
        output.write(le(position, width)); output.write(le(node.properties().size(), width)); output.write(le(properties.size(), width));
        output.write(name.length); output.write(name); output.write(properties.toByteArray()); output.write(children.toByteArray());
        return output.toByteArray();
    }

    private static byte[] le(long value, int size) {
        var bytes = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        if (size == 8) bytes.putLong(value); else bytes.putInt((int) value);
        return bytes.array();
    }
}
