package cn.minerealms.rigworks.unity.model;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Unity 2019.3+ ModelImporter identifiers (fileIdsGeneration 2), including signed 64-bit IDs. */
public final class UnityModelIdentities {
    private static final long P1 = 0x9e3779b185ebca87L;
    private static final long P2 = 0xc2b2ae3d27d4eb4fL;
    private static final long P3 = 0x165667b19e3779f9L;
    private static final long P4 = 0x85ebca77c2b2ae63L;
    private static final long P5 = 0x27d4eb2f165667c5L;

    private UnityModelIdentities() {}

    public static long gameObject(String path) { return imported("GameObject", path, null); }

    public static long transform(String path) { return component(path, "Transform"); }

    public static long component(String path, String type) { return imported(type, path, type); }

    public static long subAsset(String type, String name) { return identifier(type, name, 0); }

    public static long identifier(String type, String name, long offset) {
        Objects.requireNonNull(type); Objects.requireNonNull(name);
        if (type.isEmpty() || type.indexOf('\0') >= 0 || name.indexOf('\0') >= 0)
            throw new IllegalArgumentException("Invalid Unity object identifier");
        return xxHash64(("Type:" + type + "->" + name + offset).getBytes(StandardCharsets.UTF_8));
    }

    private static long imported(String type, String path, String suffix) {
        Objects.requireNonNull(path);
        if (path.startsWith("/") || path.endsWith("/") || path.contains("//") || path.indexOf('\0') >= 0)
            throw new IllegalArgumentException("Expected a Unity hierarchy path relative to the imported model root");
        // Unity deliberately uses 'root' here, independently of the FBX filename or displayed root name.
        return identifier(type, "//RootNode/root" + (path.isEmpty() ? "" : "/" + path)
                + (suffix == null ? "" : "/" + suffix), 0);
    }

    static long xxHash64(byte[] bytes) {
        var input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        long hash;
        if (bytes.length >= 32) {
            long a = P1 + P2, b = P2, c = 0, d = -P1;
            do {
                a = round(a, input.getLong()); b = round(b, input.getLong());
                c = round(c, input.getLong()); d = round(d, input.getLong());
            } while (input.remaining() >= 32);
            hash = Long.rotateLeft(a, 1) + Long.rotateLeft(b, 7) + Long.rotateLeft(c, 12) + Long.rotateLeft(d, 18);
            hash = merge(hash, a); hash = merge(hash, b); hash = merge(hash, c); hash = merge(hash, d);
        } else hash = P5;
        hash += bytes.length;
        while (input.remaining() >= 8) hash = Long.rotateLeft(hash ^ round(0, input.getLong()), 27) * P1 + P4;
        if (input.remaining() >= 4) hash = Long.rotateLeft(hash ^ Integer.toUnsignedLong(input.getInt()) * P1, 23) * P2 + P3;
        while (input.hasRemaining()) hash = Long.rotateLeft(hash ^ Byte.toUnsignedLong(input.get()) * P5, 11) * P1;
        hash ^= hash >>> 33; hash *= P2; hash ^= hash >>> 29; hash *= P3; hash ^= hash >>> 32;
        return hash;
    }

    private static long round(long hash, long value) { return Long.rotateLeft(hash + value * P2, 31) * P1; }
    private static long merge(long hash, long value) { return (hash ^ round(0, value)) * P1 + P4; }
}
