package cn.minerealms.rigworks.unity.importing;

import cn.minerealms.rigworks.character.importing.AvatarImportControl;
import cn.minerealms.rigworks.unity.archive.UnityPackageArchive;
import cn.minerealms.rigworks.unity.archive.UnityPackageReader;
import cn.minerealms.rigworks.unity.graph.UnityAssetGraph;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Static inspection never loads source scripts, replaces a profile, or calls Unity. */
public final class UnityImportService {
    private static final org.apache.logging.log4j.Logger LOGGER = org.apache.logging.log4j.LogManager.getLogger("rigworks.unity");
    @FunctionalInterface public interface SourcePicker { Optional<Path> choose() throws IOException; }
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "RigWorks-unity-inspect"); thread.setDaemon(true); return thread;
    });
    private static final AtomicBoolean BUSY = new AtomicBoolean();

    private UnityImportService() {}

    public static boolean busy() { return BUSY.get(); }

    public static CompletableFuture<UnityInspection> inspectAsync(SourcePicker picker, Path staging,
                                                                 UnityImportOptions options, AvatarImportControl control) {
        Objects.requireNonNull(picker); Objects.requireNonNull(staging);
        Objects.requireNonNull(options); Objects.requireNonNull(control);
        if (!BUSY.compareAndSet(false, true))
            return CompletableFuture.failedFuture(new IOException("A Unity package inspection is already running"));
        var result = new CompletableFuture<UnityInspection>();
        result.whenComplete((inspection, error) -> {
            if (result.isCancelled()) control.cancel();
        });
        WORKER.execute(() -> {
            Path selectedSource = null;
            UnityInspection inspection = null;
            try {
                control.checkCancelled();
                var source = picker.choose();
                control.checkCancelled();
                if (source.isPresent()) {
                    selectedSource = source.get().toAbsolutePath().normalize();
                    inspection = inspect(selectedSource, staging, options, control);
                }
                synchronized (control) {
                    control.checkCancelled();
                    control.complete(inspection == null ? "No file selected" : "Inspection ready");
                }
                BUSY.set(false);
                if (result.complete(inspection)) inspection = null;
                else if (inspection != null) { inspection.close(); inspection = null; }
            } catch (Throwable error) {
                if (inspection != null) try { inspection.close(); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
                var failedStage = control.progress().stage();
                control.fail(error);
                if (control.progress().stage() != AvatarImportControl.Stage.CANCELLED)
                    LOGGER.warn("Unity package inspection failed source={} stage={}", selectedSource, failedStage, error);
                BUSY.set(false);
                result.completeExceptionally(error);
            }
        });
        return result;
    }

    public static UnityInspection inspect(Path source, Path staging, UnityImportOptions options,
                                          AvatarImportControl control) throws IOException {
        control.checkCancelled();
        control.update(AvatarImportControl.Stage.READING, 0, 0, "Extracting " + source.getFileName());
        UnityPackageArchive archive = UnityPackageReader.extract(source, staging, options.archive(), control::isCancelled);
        try {
            control.update(AvatarImportControl.Stage.ANALYZING, 0, 0, "Analyzing Unity assets and references");
            var graph = UnityAssetGraph.analyze(archive, options.graph(), control::isCancelled);
            control.checkCancelled();
            return new UnityInspection(source, archive, graph);
        } catch (Throwable error) {
            try { archive.close(); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
    }
}
