package cn.minerealms.rigworks.unity.importing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class UnityWorkerPackageCliTest {
    @TempDir Path directory;

    @Test void existingOutputIsRetainedBeforeAnyImportStarts() throws Exception {
        Path output = directory.resolve("existing.rig.zip");
        Files.writeString(output, "retained");
        assertThrows(IOException.class, () -> UnityWorkerPackageCli.build(directory.resolve("missing"), output));
        assertEquals("retained", Files.readString(output));
    }

    @Test void missingSourceCreatesNoOutputOrStaging() throws Exception {
        Path output = directory.resolve("new.rig.zip");
        assertThrows(IOException.class, () -> UnityWorkerPackageCli.build(directory.resolve("missing"), output));
        try (var entries = Files.list(directory)) { assertEquals(0, entries.count()); }
    }

    @Test void malformedReportFailsBeforeNativeImportAndRetainsSource() throws Exception {
        Path source = source("{broken");
        assertThrows(IOException.class, () -> UnityWorkerPackageCli.build(source, directory.resolve("new.rig.zip")));
        assertEquals("fixture", Files.readString(source.resolve("model.glb")));
        try (var entries = Files.list(directory)) { assertEquals(1, entries.count()); }
    }

    @Test void duplicateKeysAreRejectedBeforeNativeImport() throws Exception {
        Path source = source("{\"version\":1,\"version\":2}");
        var error = assertThrows(IOException.class, () -> UnityWorkerPackageCli.build(source, directory.resolve("new.rig.zip")));
        assertTrue(error.getMessage().contains("Duplicate"));
    }

    @Test void excessJsonDepthIsRejectedBeforeNativeImport() throws Exception {
        Path source = source("[".repeat(66) + "0" + "]".repeat(66));
        var error = assertThrows(IOException.class, () -> UnityWorkerPackageCli.build(source, directory.resolve("new.rig.zip")));
        assertTrue(error.getMessage().contains("depth/node"));
    }

    private Path source(String report) throws IOException {
        Path source = Files.createDirectory(directory.resolve("source"));
        Files.writeString(source.resolve("model.glb"), "fixture");
        Files.writeString(source.resolve("rigworks-unity-source.json"), report);
        return source;
    }
}
