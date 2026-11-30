package cn.minerealms.rigworks.character.importing;

import cn.minerealms.assimploader.core.AssimpModelLoader;
import cn.minerealms.assimploader.core.ModelImportMode;
import cn.minerealms.assimploader.model.AssimpScene;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AvatarImportPreparationTest {
    @TempDir Path directory;

    @Test void boundedReadReportsTheActualBytesAndRejectsOversizedFilesBeforeAllocating() throws Exception {
        byte[] expected = new byte[150_000];
        new java.util.Random(17).nextBytes(expected);
        Path source = Files.write(directory.resolve("source.fixture"), expected);
        var control = new AvatarImportControl();
        assertArrayEquals(expected, AvatarImportRegistry.readSource(source, control));
        assertEquals(AvatarImportControl.Stage.READING, control.progress().stage());
        assertEquals(expected.length, control.progress().completed());
        assertEquals(expected.length, control.progress().total());

        Path oversized = directory.resolve("oversized.fixture");
        try (var output = FileChannel.open(oversized, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, StandardOpenOption.SPARSE)) {
            output.position(256L * 1024 * 1024);
            output.write(ByteBuffer.wrap(new byte[]{1}));
        }
        var untouched = new AvatarImportControl();
        assertThrows(IOException.class, () -> AvatarImportRegistry.readSource(oversized, untouched));
        assertEquals(AvatarImportControl.Stage.SELECTING, untouched.progress().stage());
    }

    @Test void cancellationWinsBeforeTheSourceFilesystemIsAccessed() {
        var control = new AvatarImportControl();
        control.cancel();
        assertThrows(InterruptedIOException.class,
                () -> AvatarImportRegistry.readSource(directory.resolve("does-not-exist.fixture"), control));
    }

    @Test void defaultPreparationPreservesSourceDirectoryForLoadAndApply() throws Exception {
        byte[] sourceBytes = "o Triangle\nv 0 0 0\nv 1 0 0\nv 0 1 0\nf 1 2 3\n".getBytes(StandardCharsets.UTF_8);
        Path source = Files.write(directory.resolve("avatar.fixture"), sourceBytes);
        Path texture = Files.write(directory.resolve("color.png"), new byte[]{4});
        var loaded = new AtomicReference<AvatarImportContext>();
        var applied = new AtomicReference<AvatarImportContext>();
        var appliedScene = new AtomicReference<AssimpScene>();
        AvatarImportHandler handler = new FixtureHandler() {
            @Override public AssimpScene load(AvatarImportContext context) throws IOException {
                loaded.set(context);
                assertEquals(texture.toRealPath(), context.resolve("color.png"));
                return new AssimpModelLoader().loadModelFromMemory("fixture.obj", context.bytes(), ModelImportMode.DYNAMIC);
            }
            @Override public void apply(AvatarImportContext context, AssimpScene scene) {
                applied.set(context);
                appliedScene.set(scene);
            }
        };
        var registry = new AvatarImportRegistry();
        registry.register(handler);
        var control = new AvatarImportControl();
        try (var prepared = registry.prepare(source, control)) {
            assertNotNull(prepared.scene());
            assertEquals(source.toRealPath(), loaded.get().sourcePath());
            assertArrayEquals(sourceBytes, loaded.get().bytes());
            assertNull(applied.get(), "preparation must not publish a character");
            assertEquals(AvatarImportControl.Stage.PREPARING, control.progress().stage());
            control.beginApply();
            prepared.apply();
            assertSame(loaded.get(), applied.get());
            assertSame(prepared.scene(), appliedScene.get());
        }
        assertArrayEquals(sourceBytes, Files.readAllBytes(source));
        assertArrayEquals(new byte[]{4}, Files.readAllBytes(texture));
    }

    @Test void pathPreparationCanStreamWithoutAllocatingAnInputByteArray() throws Exception {
        Path source = Files.createFile(directory.resolve("empty.fixture"));
        var received = new AtomicReference<Path>();
        var closes = new AtomicInteger();
        var prepared = new PreparedAvatarImport() {
            @Override public AssimpScene scene() { return null; }
            @Override public void apply() { fail("Preparation must not invoke apply"); }
            @Override public void close() { closes.incrementAndGet(); }
        };
        var registry = new AvatarImportRegistry();
        registry.register(new FixtureHandler() {
            @Override public PreparedAvatarImport prepare(Path file, AvatarImportControl control) {
                received.set(file);
                return prepared;
            }
        });
        try (var result = registry.prepare(source, new AvatarImportControl())) {
            assertSame(prepared, result);
            assertEquals(source, received.get());
            assertEquals(0, closes.get());
        }
        assertEquals(1, closes.get());
        assertTrue(Files.exists(source));
    }

    @Test void workerCancellationClosesPreparedResourcesAndNeverTouchesClientPublication() throws Exception {
        Path source = Files.createFile(directory.resolve("cancel.fixture"));
        Path staged = directory.resolve("owned.tmp");
        Path sibling = Files.writeString(directory.resolve("keep.txt"), "keep");
        var closes = new AtomicInteger();
        var applies = new AtomicInteger();
        var registry = new AvatarImportRegistry();
        registry.register(new FixtureHandler() {
            @Override public PreparedAvatarImport prepare(Path file, AvatarImportControl control) throws IOException {
                Files.writeString(staged, "owned");
                control.cancel();
                return new PreparedAvatarImport() {
                    @Override public AssimpScene scene() { return null; }
                    @Override public void apply() { applies.incrementAndGet(); }
                    @Override public void close() throws IOException { closes.incrementAndGet(); Files.delete(staged); }
                };
            }
        });
        var control = new AvatarImportControl();
        var failure = assertThrows(ExecutionException.class,
                () -> registry.importFromPath(source, control).get(5, TimeUnit.SECONDS));
        assertInstanceOf(InterruptedIOException.class, failure.getCause());
        assertEquals(AvatarImportControl.Stage.CANCELLED, control.progress().stage());
        assertEquals(1, closes.get());
        assertEquals(0, applies.get());
        assertFalse(Files.exists(staged));
        assertEquals("keep", Files.readString(sibling));
    }

    @Test void workerPreparationFailureReleasesTheImportOwnerAndKeepsItsError() throws Exception {
        Path source = Files.createFile(directory.resolve("failed.fixture"));
        var calls = new AtomicInteger();
        var registry = new AvatarImportRegistry();
        registry.register(new FixtureHandler() {
            @Override public PreparedAvatarImport prepare(Path file, AvatarImportControl control) throws IOException {
                calls.incrementAndGet();
                throw new IOException("Invalid source fixture");
            }
        });
        for (int attempt = 0; attempt < 2; attempt++) {
            var control = new AvatarImportControl();
            var failure = assertThrows(ExecutionException.class,
                    () -> registry.importFromPath(source, control).get(5, TimeUnit.SECONDS));
            assertEquals("Invalid source fixture", failure.getCause().getMessage());
            assertEquals(AvatarImportControl.Stage.FAILED, control.progress().stage());
        }
        assertEquals(2, calls.get());
    }

    @Test void cleanupFailureIsSuppressedUnderTheOriginalCancellation() throws Exception {
        Path source = Files.createFile(directory.resolve("cleanup.fixture"));
        var registry = new AvatarImportRegistry();
        registry.register(new FixtureHandler() {
            @Override public PreparedAvatarImport prepare(Path file, AvatarImportControl control) {
                control.cancel();
                return new PreparedAvatarImport() {
                    @Override public AssimpScene scene() { return null; }
                    @Override public void apply() { fail("Cancelled import cannot publish"); }
                    @Override public void close() throws IOException { throw new IOException("Fixture cleanup failed"); }
                };
            }
        });
        var failure = assertThrows(ExecutionException.class,
                () -> registry.importFromPath(source, new AvatarImportControl()).get(5, TimeUnit.SECONDS));
        var cause = assertInstanceOf(InterruptedIOException.class, failure.getCause());
        assertEquals(1, cause.getSuppressed().length);
        assertEquals("Fixture cleanup failed", cause.getSuppressed()[0].getMessage());
    }

    @Test void defaultPreparationRejectsNullScenesWithoutApplying() throws Exception {
        Path source = Files.write(directory.resolve("invalid.fixture"), new byte[]{1});
        var handler = new FixtureHandler() {
            @Override public AssimpScene load(String name, byte[] bytes) { return null; }
        };
        var error = assertThrows(IOException.class, () -> handler.prepare(source, new AvatarImportControl()));
        assertTrue(error.getMessage().contains("Import produced no scene"));
    }

    private abstract static class FixtureHandler implements AvatarImportHandler {
        @Override public String id() { return "preparation-fixture"; }
        @Override public List<String> extensions() { return List.of("fixture"); }
        @Override public AssimpScene load(String name, byte[] bytes) { throw new AssertionError("Unexpected byte-only load"); }
        @Override public void apply(String name, byte[] bytes, AssimpScene scene) { throw new AssertionError("Unexpected byte-only apply"); }
    }
}
