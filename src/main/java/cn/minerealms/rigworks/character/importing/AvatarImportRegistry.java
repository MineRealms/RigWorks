package cn.minerealms.rigworks.character.importing;

import cn.minerealms.assimploader.AssimpLoader;
import cn.minerealms.assimploader.client.ui.NativeFileDialogs;
import cn.minerealms.assimploader.model.AssimpScene;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.io.EOFException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ordered registry of {@link AvatarImportHandler}s. This is the single entry point used by
 * RigWorks' own UI: it opens a file picker filtered by the registered handlers' extensions,
 * then dispatches the chosen file to the first handler that accepts its extension.
 */
public final class AvatarImportRegistry {
    private static final AvatarImportRegistry INSTANCE = new AvatarImportRegistry();
    private static final int MAX_IMPORT_BYTES = 256 * 1024 * 1024;
    private static final ExecutorService IMPORT_WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "RigWorks-avatar-import");
        thread.setDaemon(true);
        return thread;
    });

    private final List<AvatarImportHandler> handlers = new ArrayList<>();
    private final AtomicBoolean importing = new AtomicBoolean();

    /** Creates a fresh registry preloaded with the built-in handlers. */
    public AvatarImportRegistry() {
        register(new YsmAvatarImportHandler());
        register(new MmdAvatarImportHandler());
    }

    public static AvatarImportRegistry get() {
        return INSTANCE;
    }

    /** Registers a handler at the end of the ordered chain. */
    public synchronized void register(AvatarImportHandler handler) {
        if (handler == null) throw new IllegalArgumentException("Import handler is null");
        if (handler.id() == null || handler.id().isBlank())
            throw new IllegalArgumentException("Import handler needs an id");
        if (handler.extensions() == null || handler.extensions().isEmpty())
            throw new IllegalArgumentException("Import handler " + handler.id() + " has no extensions");
        for (AvatarImportHandler existing : handlers)
            if (existing.id().equals(handler.id()))
                throw new IllegalArgumentException("Duplicate import handler id: " + handler.id());
        handlers.add(handler);
    }

    /** Snapshot of the registered handlers, in registration order. */
    public synchronized List<AvatarImportHandler> handlers() {
        return List.copyOf(handlers);
    }

    public boolean accepts(String name) {
        return handlerFor(name) != null;
    }

    /** Decode bytes with the handler matching the file name's extension. */
    public AssimpScene load(String name, byte[] bytes) throws IOException {
        AvatarImportHandler handler = handlerFor(name);
        if (handler == null) throw unsupported(name);
        return handler.load(name, bytes);
    }

    public AssimpScene load(AvatarImportContext source) throws IOException {
        AvatarImportHandler handler = handlerFor(source.name());
        if (handler == null) throw unsupported(source.name());
        return handler.load(source);
    }

    /** Apply a decoded scene with the handler matching the file name's extension. */
    public void apply(String name, byte[] bytes, AssimpScene scene) throws IOException {
        AvatarImportHandler handler = handlerFor(name);
        if (handler == null) throw unsupported(name);
        handler.apply(name, bytes, scene);
    }

    private static IOException unsupported(String name) {
        if (name != null && name.toLowerCase(Locale.ROOT).endsWith(".mxc"))
            return new IOException("Modern YSM/MXC containers are not supported by this importer: " + name);
        return new IOException("No avatar import handler for: " + name);
    }

    /**
     * Opens RigWorks' file picker filtered by the extensions of the given handler ids, or by
     * every registered handler when no ids are supplied. Returns a future completed on the
     * client thread after the chosen file has been loaded and applied.
     */
    public CompletableFuture<Void> importFromDisk(String... handlerIds) {
        return importFromDisk(new AvatarImportControl(), handlerIds);
    }

    public CompletableFuture<Void> importFromDisk(AvatarImportControl control, String... handlerIds) {
        Set<String> ids = handlerIds == null || handlerIds.length == 0 ? null : new java.util.HashSet<>(java.util.Arrays.asList(handlerIds));
        List<String> patterns = new ArrayList<>();
        for (AvatarImportHandler handler : handlers()) {
            if (ids != null && !ids.contains(handler.id())) continue;
            for (String extension : handler.extensions()) {
                String pattern = "*." + extension.toLowerCase(Locale.ROOT);
                if (!patterns.contains(pattern)) patterns.add(pattern);
            }
        }
        if (patterns.isEmpty())
            return CompletableFuture.failedFuture(new IOException("No matching avatar import handlers"));
        return startImport(control, () -> NativeFileDialogs.openFile("Import avatar", null, patterns, "Avatar model files"));
    }

    /** Uses the same serialized preparation/publication owner as the picker-based flow. */
    public CompletableFuture<Void> importFromPath(Path file, AvatarImportControl control) {
        if (file == null || handlerFor(file.getFileName().toString()) == null)
            return CompletableFuture.failedFuture(new IOException("No avatar import handler for: " + file));
        return startImport(control, () -> Optional.of(file));
    }

    public PreparedAvatarImport prepare(Path file, AvatarImportControl control) throws IOException {
        String name = file.getFileName().toString();
        AvatarImportHandler handler = handlerFor(name);
        if (handler == null) throw unsupported(name);
        return handler.prepare(file, control);
    }

    @FunctionalInterface private interface SourcePicker { Optional<Path> choose() throws IOException; }

    private CompletableFuture<Void> startImport(AvatarImportControl control, SourcePicker picker) {
        java.util.Objects.requireNonNull(control, "Import control");
        if (!importing.compareAndSet(false, true))
            return CompletableFuture.failedFuture(new IOException("An avatar import is already running"));
        var result = new CompletableFuture<Void>();
        var released = result.whenComplete((ignored, error) -> importing.set(false));
        IMPORT_WORKER.execute(() -> {
            Path selectedFile = null;
            PreparedAvatarImport prepared = null;
            try {
                control.checkCancelled();
                var chosen = picker.choose();
                control.checkCancelled();
                if (chosen.isEmpty()) {
                    control.complete("No file selected");
                    result.complete(null);
                    return;
                }
                Path file = chosen.get();
                selectedFile = file;
                String name = file.getFileName().toString();
                prepared = prepare(file, control);
                control.checkCancelled();
                PreparedAvatarImport ready = prepared;
                Minecraft.getInstance().execute(() -> {
                    Throwable failure = null;
                    try (ready) {
                        control.beginApply();
                        ready.apply();
                    } catch (Throwable error) {
                        failure = error;
                    }
                    if (failure == null) {
                        control.complete("Avatar import complete");
                        result.complete(null);
                    } else {
                        control.fail(failure);
                        AssimpLoader.LOGGER.warn("Avatar import apply failed file={} handler={}; current profile retained",
                                file, handlerFor(name).id(), failure);
                        result.completeExceptionally(failure);
                    }
                });
                prepared = null;
            } catch (Throwable error) {
                if (prepared != null) try { prepared.close(); }
                catch (IOException cleanup) { error.addSuppressed(cleanup); }
                control.fail(error);
                AssimpLoader.LOGGER.warn("Avatar import worker failed selectedFile={} stage=read-or-load",
                        selectedFile, error);
                result.completeExceptionally(error);
            }
        });
        // Cancelling a caller's future must not release the serialized import owner while
        // native preparation or cleanup is still running. Cancellation uses the control.
        return released.copy();
    }

    static byte[] readSource(Path file) throws IOException {
        return readSource(file, new AvatarImportControl());
    }

    static byte[] readSource(Path file, AvatarImportControl control) throws IOException {
        control.checkCancelled();
        if (!Files.isRegularFile(file)) throw new IOException("Avatar source must be a regular file");
        long size = Files.size(file);
        if (size < 1 || size > MAX_IMPORT_BYTES)
            throw new IOException("Avatar source must be between 1 byte and 256 MiB");
        String detail = "Reading " + file.getFileName();
        control.update(AvatarImportControl.Stage.READING, 0, size, detail);
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = new byte[(int) size];
            for (int offset = 0; offset < bytes.length;) {
                control.checkCancelled();
                int count = input.read(bytes, offset, Math.min(65536, bytes.length - offset));
                if (count < 0) throw new EOFException("Avatar source changed while being read");
                offset += count;
                control.update(AvatarImportControl.Stage.READING, offset, size, detail);
            }
            control.checkCancelled();
            if (input.read() != -1) throw new IOException("Avatar source changed while being read");
            return bytes;
        }
    }

    private synchronized AvatarImportHandler handlerFor(String name) {
        if (name == null) return null;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return null;
        String extension = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (AvatarImportHandler handler : handlers)
            for (String candidate : handler.extensions())
                if (extension.equals(candidate.toLowerCase(Locale.ROOT))) return handler;
        return null;
    }
}
