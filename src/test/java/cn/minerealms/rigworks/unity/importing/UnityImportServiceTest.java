package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.character.importing.AvatarImportControl;
import cn.minerealms.rigworks.internal.apache.commons.compress.archivers.tar.TarArchiveEntry;
import cn.minerealms.rigworks.internal.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import cn.minerealms.rigworks.internal.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import com.google.gson.JsonParser;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class UnityImportServiceTest {
    private static final String GUID = "11111111111111111111111111111111";
    @TempDir Path temporary;

    @Test void reportAndExplicitExtractionPreserveSourceAndNeverClaimConversion() throws Exception {
        Path source = fixture();
        Path staging = temporary.resolve("stage");
        Path owned;
        var control = new AvatarImportControl();
        try (var inspection = UnityImportService.inspect(source, staging, UnityImportOptions.defaults(), control)) {
            owned = inspection.archive().root();
            assertEquals(1, inspection.graph().candidates().size());
            Path report = temporary.resolve("report.json");
            var candidate = inspection.graph().candidates().get(0);
            inspection.writeReport(report, candidate, control);
            var json = JsonParser.parseString(Files.readString(report)).getAsJsonObject();
            assertFalse(json.getAsJsonObject("inspection").get("conversionComplete").getAsBoolean());
            assertEquals(GUID, json.getAsJsonObject("selectedAvatar").get("guid").getAsString());
            assertFalse(Files.readString(report).contains(owned.toString().replace("\\", "\\\\")));
            assertEquals(1, json.getAsJsonArray("assets").size());
            assertEquals(2, json.getAsJsonArray("assets").get(0).getAsJsonObject().getAsJsonArray("objects").size());
            Path extraction = temporary.resolve("extracted");
            inspection.copyProject(extraction, control);
            assertEquals(Files.readString(inspection.archive().byGuid().get(GUID).asset()), Files.readString(extraction.resolve("Assets/Avatar.prefab")));
            assertTrue(Files.isRegularFile(extraction.resolve("Assets/Avatar.prefab.meta")));
            assertThrows(IOException.class, () -> inspection.copyProject(extraction, control));
            assertThrows(IOException.class, () -> inspection.writeReport(report, candidate, control));
            assertTrue(Files.isRegularFile(report), "An existing report must survive a rejected overwrite");
        }
        assertFalse(Files.exists(owned));
        assertTrue(Files.isRegularFile(source));
        assertTrue(Files.isRegularFile(temporary.resolve("extracted/Assets/Avatar.prefab")));
    }

    @Test void cancelledReportRemovesOnlyItsOwnIncompleteFile() throws Exception {
        try (var inspection = UnityImportService.inspect(fixture(), temporary.resolve("stage"), UnityImportOptions.defaults(), new AvatarImportControl())) {
            var cancelled = new AvatarImportControl(); cancelled.cancel();
            Path report = temporary.resolve("cancelled.json");
            Path keep = Files.writeString(temporary.resolve("keep.json"), "keep");
            assertThrows(InterruptedIOException.class, () -> inspection.writeReport(report, null, cancelled));
            assertFalse(Files.exists(report));
            assertEquals("keep", Files.readString(keep));
            Path output = temporary.resolve("cancelled-project");
            assertThrows(InterruptedIOException.class, () -> inspection.copyProject(output, cancelled));
            assertFalse(Files.exists(output));
        }
    }

    @Test void asyncInspectionIsSerializedAndCooperativeCancellationCleansStaging() throws Exception {
        Path source = fixture(), staging = temporary.resolve("stage");
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var control = new AvatarImportControl();
        var pending = UnityImportService.inspectAsync(() -> {
            entered.countDown();
            try { if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("Fixture timed out"); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new InterruptedIOException("Fixture interrupted"); }
            return Optional.of(source);
        }, staging, UnityImportOptions.defaults(), control);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(UnityImportService.busy());
            var second = UnityImportService.inspectAsync(Optional::empty, staging, UnityImportOptions.defaults(), new AvatarImportControl());
            assertTrue(second.isCompletedExceptionally());
            control.cancel();
        } finally { resume.countDown(); }
        assertThrows(java.util.concurrent.ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
        assertEquals(AvatarImportControl.Stage.CANCELLED, control.progress().stage());
        assertFalse(UnityImportService.busy());
        assertFalse(Files.exists(staging));
        assertNull(UnityImportService.inspectAsync(Optional::empty, staging, UnityImportOptions.defaults(), new AvatarImportControl()).get(5, TimeUnit.SECONDS));
    }

    @Test void failedInspectionLogsItsSelectedSourceAndOperationStage() throws Exception {
        Path source = Files.writeString(temporary.resolve("broken-avatar.unitypackage"), "not a gzip archive");
        var events = new CopyOnWriteArrayList<LogEvent>();
        var appender = new AbstractAppender("unity-import-source-test", null, PatternLayout.createDefaultLayout(), true, Property.EMPTY_ARRAY) {
            @Override public void append(LogEvent event) { events.add(event.toImmutable()); }
        };
        var logger = (Logger) LogManager.getLogger("rigworks.unity");
        Level previous = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        try {
            var control = new AvatarImportControl();
            var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> UnityImportService.inspectAsync(() -> Optional.of(source), temporary.resolve("stage"),
                            UnityImportOptions.defaults(), control).get(5, TimeUnit.SECONDS));
            assertEquals(AvatarImportControl.Stage.FAILED, control.progress().stage());
            var event = events.stream().filter(value -> value.getMessage().getFormattedMessage().contains("Unity package inspection failed"))
                    .findFirst().orElseThrow();
            assertTrue(event.getMessage().getFormattedMessage().contains(source.toAbsolutePath().normalize().toString()));
            assertTrue(event.getMessage().getFormattedMessage().contains("stage=READING"));
            assertSame(failure.getCause(), event.getThrown());
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }
    }

    private Path fixture() throws IOException {
        Path file = temporary.resolve("avatar.unitypackage");
        try (var output = new TarArchiveOutputStream(new GzipCompressorOutputStream(Files.newOutputStream(file)))) {
            for (var entry : Map.of(
                    "pathname", "Assets/Avatar.prefab\n",
                    "asset.meta", "fileFormatVersion: 2\nguid: " + GUID + "\n",
                    "asset", "%YAML 1.1\n%TAG !u! tag:unity3d.com,2011:\n--- !u!1 &1\nGameObject:\n  m_Name: Fixture\n--- !u!4 &4\nTransform:\n  m_GameObject: {fileID: 1}\n  m_Father: {fileID: 0}\n").entrySet()) {
                byte[] bytes = entry.getValue().getBytes(StandardCharsets.UTF_8);
                var member = new TarArchiveEntry(GUID + "/" + entry.getKey()); member.setSize(bytes.length);
                output.putArchiveEntry(member); output.write(bytes); output.closeArchiveEntry();
            }
        }
        return file;
    }
}
