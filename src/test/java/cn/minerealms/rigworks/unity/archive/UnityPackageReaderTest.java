package cn.minerealms.rigworks.unity.archive;

import cn.minerealms.rigworks.internal.apache.commons.compress.archivers.tar.TarArchiveEntry;
import cn.minerealms.rigworks.internal.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import cn.minerealms.rigworks.internal.apache.commons.compress.archivers.tar.TarConstants;
import cn.minerealms.rigworks.internal.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class UnityPackageReaderTest {
    private static final String A = "0123456789abcdef0123456789abcdef";
    private static final String B = "fedcba9876543210fedcba9876543210";
    private static final UnityPackageReader.Limits NORMAL = new UnityPackageReader.Limits(
            4 * 1024 * 1024, 8 * 1024 * 1024, 4 * 1024 * 1024, 200, 65536);

    @TempDir Path temp;

    @Test void restoresLatePathnamesAndHashesWithoutRetainingAssetBytes() throws Exception {
        byte[] bytes = new byte[180_000];
        for (int index = 0; index < bytes.length; index++) bytes[index] = (byte) (index * 31);
        Path sibling = Files.createDirectories(temp.resolve("stage")).resolve("keep.txt");
        Files.writeString(sibling, "untouched");
        Path source = archive(List.of(file(A + "/asset", bytes), file(A + "/preview.png", bytes("preview")),
                file(A + "/asset.meta", meta(A, false)), file(A + "/pathname", bytes("Assets/Models/model.fbx\n")),
                file(B + "/pathname", bytes("Assets/Models\n")), file(B + "/asset.meta", meta(B, true))));
        Path extracted;
        try (var result = UnityPackageReader.extract(source, sibling.getParent(), NORMAL, () -> false)) {
            extracted = result.root();
            var asset = result.byGuid().get(A);
            assertEquals(asset, result.byPath().get("Assets/Models/model.fbx"));
            assertEquals(A, asset.archiveKey());
            assertEquals(A, asset.guid());
            assertEquals(bytes.length, asset.bytes());
            assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), asset.sha256());
            assertArrayEquals(bytes, Files.readAllBytes(asset.asset()));
            assertEquals(result.projectRoot().resolve("Assets/Models/model.fbx"), asset.asset());
            assertTrue(Files.isRegularFile(asset.meta()));
            assertTrue(result.byGuid().get(B).directory());
            assertNull(result.byGuid().get(B).asset());
            assertTrue(result.warnings().isEmpty());
            assertThrows(UnsupportedOperationException.class, () -> result.byPath().clear());
            assertThrows(UnsupportedOperationException.class, () -> result.warnings().add("bad"));
        }
        assertFalse(Files.exists(extracted));
        assertEquals("untouched", Files.readString(sibling));
    }

    @Test void acceptsMissingMetaWithWarningAndUtf8Pathname() throws Exception {
        String name = "Assets/\u5c0f\u5186/\u30e2\u30c7\u30eb.fbx";
        Path source = archive(List.of(file(A + "/asset", bytes("model")),
                file(A + "/pathname", bytes("\ufeff" + name + "\n"))));
        var result = UnityPackageReader.extract(source, temp.resolve("stage"));
        assertTrue(Files.exists(result.byPath().get(name).asset()));
        assertNull(result.byGuid().get(A).meta());
        assertEquals(1, result.warnings().size());
        result.close();
        result.close();
    }

    @Test void rejectsUnsafeProjectPathsAndCleansItsTemporaryDirectory() throws Exception {
        for (String path : List.of("../escape.fbx", "/Assets/a.fbx", "C:/Assets/a.fbx", "\\\\server\\Assets\\a",
                "Assets/../a", "Assets//a", "Assets/./a", "Assets/a\\b", "Assets/a:stream", "Assets/CON.txt",
                "Assets/com1", "Assets/LPT\u00b9.txt", "Assets/a.", "Assets/a ", "Assets/a?b", "Library/a", "assets/a")) {
            assertRejected(archive(resources(A, path)), NORMAL, path);
        }
    }

    @Test void rejectsArchiveTraversalUnknownMembersAndCaseAliases() throws Exception {
        for (String member : List.of("../" + A + "/asset", "/" + A + "/asset", "C:/" + A + "/asset",
                "\\\\server\\" + A + "\\asset", A + "/../asset", A + "/asset/child", A + "/code.cs", A + "/ASSET")) {
            assertRejected(archive(List.of(file(member, bytes("data")))), NORMAL, member);
        }
        var duplicate = resources(A, "Assets/a.fbx");
        duplicate.add(file(A + "/asset", bytes("duplicate")));
        assertRejected(archive(duplicate), NORMAL, "duplicate member");
        var caseAlias = resources(A, "Assets/a.fbx");
        caseAlias.add(file(A.toUpperCase() + "/preview.png", bytes("preview")));
        assertRejected(archive(caseAlias), NORMAL, "archive GUID case alias");
    }

    @Test void rejectsConflictingAssetsImplicitDirectoriesAndMetaNames() throws Exception {
        for (List<String> paths : List.of(List.of("Assets/a.fbx", "Assets/A.fbx"),
                List.of("Assets/Models/a.fbx", "Assets/models/b.fbx"), List.of("Assets/a", "Assets/a/b.fbx"),
                List.of("Assets/a", "Assets/a.meta"), List.of("Assets/\u00e9.fbx", "Assets/e\u0301.fbx"))) {
            var entries = resources(A, paths.get(0));
            entries.addAll(resources(B, paths.get(1)));
            assertRejected(archive(entries), NORMAL, paths.toString());
        }
    }

    @Test void rejectsGuidMismatchesMissingAssetsAndMalformedMetadata() throws Exception {
        var mismatch = resources(A, "Assets/a.fbx");
        mismatch.set(1, file(A + "/asset.meta", meta(B, false)));
        assertRejected(archive(mismatch), NORMAL, "GUID mismatch");
        for (byte[] metadata : List.of(bytes("guid: invalid\n"), bytes("guid: " + A + "\nguid: " + A + "\n"),
                new byte[]{(byte) 0xc3, 0x28}, bytes("guid: " + A + "\0\n"))) {
            var entries = resources(A, "Assets/a.fbx");
            entries.set(1, file(A + "/asset.meta", metadata));
            assertRejected(archive(entries), NORMAL, "invalid metadata");
        }
        assertRejected(archive(List.of(file(A + "/pathname", bytes("Assets/empty")),
                file(A + "/asset.meta", meta(A, false)))), NORMAL, "missing asset");
        assertRejected(archive(List.of(file(A + "/asset", bytes("data")))), NORMAL, "missing pathname");
        assertRejected(archive(List.of(file(A + "/pathname", new byte[]{(byte) 0xff}),
                file(A + "/asset", bytes("data")))), NORMAL, "non-UTF8 pathname");
    }

    @Test void rejectsLinksAndSpecialTarEntries() throws Exception {
        for (byte type : new byte[]{TarConstants.LF_SYMLINK, TarConstants.LF_LINK, TarConstants.LF_FIFO,
                TarConstants.LF_CHR, TarConstants.LF_GNUTYPE_SPARSE, TarConstants.LF_GNUTYPE_LONGLINK}) {
            var entry = new TarArchiveEntry(A + "/asset", type);
            entry.setLinkName("../../outside");
            entry.setSize(0);
            assertRejected(archive(List.of(new Fixture(entry, new byte[0]))), NORMAL, "TAR entry type " + type);
        }
    }

    @Test void enforcesCompressedExpandedMemberMetadataAndEntryCountBudgets() throws Exception {
        Path source = archive(resources(A, "Assets/a.fbx"));
        long compressed = Files.size(source);
        assertRejected(source, new UnityPackageReader.Limits(compressed - 1, 8192, 4096, 20, 1024), "compressed bytes");
        assertRejected(source, new UnityPackageReader.Limits(compressed, 2048, 1024, 20, 1024), "expanded TAR bytes");
        assertRejected(source, new UnityPackageReader.Limits(compressed, 8192, 4096, 2, 1024), "member count");
        assertRejected(source, new UnityPackageReader.Limits(compressed, 8192, 8, 20, 8), "member bytes");
        assertRejected(source, new UnityPackageReader.Limits(compressed, 8192, 4096, 20, 12), "metadata bytes");
        assertThrows(IllegalArgumentException.class, () -> new UnityPackageReader.Limits(0, 1, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new UnityPackageReader.Limits(1, 1, 2, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new UnityPackageReader.Limits(1, 1, 1, 0, 1));
    }

    @Test void checksCancellationDuringStreamingAndBeforeCreatingStaging() throws Exception {
        byte[] data = new byte[700_000];
        new java.util.Random(9).nextBytes(data);
        var fixtures = resources(A, "Assets/a.fbx");
        fixtures.set(0, file(A + "/asset", data));
        Path source = archive(fixtures), stage = temp.resolve("stage");
        var calls = new AtomicInteger();
        assertThrows(InterruptedIOException.class, () -> UnityPackageReader.extract(source, stage, NORMAL,
                () -> calls.incrementAndGet() >= 40));
        assertTrue(calls.get() >= 40);
        assertEmpty(stage);
        Path absent = temp.resolve("never-created");
        assertThrows(InterruptedIOException.class, () -> UnityPackageReader.extract(source, absent, NORMAL, () -> true));
        assertFalse(Files.exists(absent));
    }

    @Test void rejectsCorruptionTruncationAndTrailingGzipMembers() throws Exception {
        byte[] validTar = tar(resources(A, "Assets/a.fbx"));
        byte[] validGzip = gzip(validTar);
        byte[] badCrc = validGzip.clone();
        badCrc[badCrc.length - 8] ^= 1;
        assertRejected(write(badCrc), NORMAL, "gzip CRC");
        assertRejected(write(Arrays.copyOf(validGzip, validGzip.length - 5)), NORMAL, "gzip trailer");
        assertRejected(write(gzip(Arrays.copyOf(validTar, 700))), NORMAL, "TAR member");
        assertRejected(write(gzip(Arrays.copyOf(validTar, validTar.length - 1024))), NORMAL, "TAR end marker");
        byte[] badHeader = validTar.clone();
        badHeader[0] ^= 1;
        assertRejected(write(gzip(badHeader)), NORMAL, "TAR checksum");
        var concatenated = new ByteArrayOutputStream();
        concatenated.write(validGzip);
        concatenated.write(gzip(new byte[]{1}));
        assertRejected(write(concatenated.toByteArray()), NORMAL, "concatenated gzip");
        byte[] garbage = Arrays.copyOf(validGzip, validGzip.length + 1);
        garbage[garbage.length - 1] = 42;
        assertRejected(write(garbage), NORMAL, "trailing bytes");
        byte[] tarGarbage = Arrays.copyOf(validTar, validTar.length + 512);
        tarGarbage[tarGarbage.length - 1] = 42;
        assertRejected(write(gzip(tarGarbage)), NORMAL, "trailing TAR payload");
    }

    @Test void validatesOriginalPaxAndGnuLongNamesBeforeLibraryNormalization() throws Exception {
        for (String path : List.of("/" + A + "/asset", "C:/" + A + "/asset", "../" + A + "/asset")) {
            var entries = resources(A, "Assets/a.fbx");
            var paxHeader = new TarArchiveEntry("pax", TarConstants.LF_PAX_EXTENDED_HEADER_LC);
            byte[] paxPayload = bytes(pax("path", path));
            paxHeader.setSize(paxPayload.length);
            entries.add(0, new Fixture(paxHeader, paxPayload));
            assertRejected(archive(entries), NORMAL, "PAX " + path);
            var longName = new TarArchiveEntry("././@LongLink", TarConstants.LF_GNUTYPE_LONGNAME);
            byte[] payload = bytes(path + "\0");
            longName.setSize(payload.length);
            entries = resources(A, "Assets/a.fbx");
            entries.add(0, new Fixture(longName, payload));
            assertRejected(archive(entries), NORMAL, "GNU " + path);
        }
        var valid = resources(A, "Assets/a.fbx");
        valid.get(0).entry().addPaxHeader("comment", "metadata");
        try (var extracted = UnityPackageReader.extract(archive(valid), temp.resolve("stage"), NORMAL, () -> false)) {
            assertEquals(1, extracted.byGuid().size());
        }
    }

    @Test void boundsPaxMetadataAndRecursiveExtensionChains() throws Exception {
        var metadata = new TarArchiveEntry("pax", TarConstants.LF_PAX_EXTENDED_HEADER_LC);
        byte[] payload = bytes(pax("comment", "x".repeat(2048)));
        metadata.setSize(payload.length);
        var entries = resources(A, "Assets/a.fbx");
        entries.add(0, new Fixture(metadata, payload));
        assertRejected(archive(entries), new UnityPackageReader.Limits(65536, 65536, 8192, 100, 1024), "PAX size");
        entries = resources(A, "Assets/a.fbx");
        for (int index = 0; index < 40; index++) {
            var header = new TarArchiveEntry("pax-" + index, TarConstants.LF_PAX_EXTENDED_HEADER_LC);
            byte[] content = bytes(pax("comment", "metadata"));
            header.setSize(content.length);
            entries.add(0, new Fixture(header, content));
        }
        assertRejected(archive(entries), NORMAL, "extension recursion");
    }

    private void assertRejected(Path source, UnityPackageReader.Limits limits, String label) throws Exception {
        Path stage = temp.resolve("stage");
        assertThrows(IOException.class, () -> UnityPackageReader.extract(source, stage, limits, () -> false), label);
        assertEmpty(stage);
    }

    private static void assertEmpty(Path stage) throws Exception {
        if (Files.exists(stage)) try (var children = Files.list(stage)) { assertEquals(0, children.count()); }
    }

    private Path archive(List<Fixture> fixtures) throws Exception { return write(gzip(tar(fixtures))); }
    private Path write(byte[] content) throws Exception {
        Path file = Files.createTempFile(temp, "package-", ".unitypackage");
        Files.write(file, content);
        return file;
    }

    private static byte[] tar(List<Fixture> fixtures) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var tar = new TarArchiveOutputStream(bytes, 512)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (var fixture : fixtures) {
                tar.putArchiveEntry(fixture.entry());
                tar.write(fixture.bytes());
                tar.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] gzip(byte[] content) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GzipCompressorOutputStream(bytes)) { gzip.write(content); }
        return bytes.toByteArray();
    }

    private static java.util.ArrayList<Fixture> resources(String key, String path) {
        return new java.util.ArrayList<>(List.of(file(key + "/asset", bytes("model data")),
                file(key + "/asset.meta", meta(key, false)), file(key + "/pathname", bytes(path + "\n"))));
    }

    private static Fixture file(String name, byte[] content) {
        var entry = new TarArchiveEntry(name, TarConstants.LF_NORMAL, true);
        entry.setSize(content.length);
        return new Fixture(entry, content);
    }

    private static byte[] meta(String key, boolean folder) {
        return bytes("fileFormatVersion: 2\nguid: " + key + "\n" + (folder ? "folderAsset: yes\n" : "ModelImporter: {}\n"));
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private record Fixture(TarArchiveEntry entry, byte[] bytes) {}

    private static String pax(String key, String value) {
        String body = " " + key + "=" + value + "\n";
        int length = body.getBytes(StandardCharsets.UTF_8).length + 1;
        while (Integer.toString(length).length() + body.getBytes(StandardCharsets.UTF_8).length != length)
            length = Integer.toString(length).length() + body.getBytes(StandardCharsets.UTF_8).length;
        return length + body;
    }
}
