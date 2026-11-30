package cn.minerealms.rigworks.character.importing;

import java.io.InterruptedIOException;
import java.util.Objects;

/** Cooperative cancellation stops before the client-side publication transaction begins. */
public final class AvatarImportControl {
    public enum Stage { SELECTING, READING, ANALYZING, PREPARING, APPLYING, CANCELLING, COMPLETE, CANCELLED, FAILED }
    public record Progress(Stage stage, long completed, long total, String detail) {
        public Progress {
            Objects.requireNonNull(stage);
            Objects.requireNonNull(detail);
            if (completed < 0 || total < 0 || (total > 0 && completed > total))
                throw new IllegalArgumentException("Invalid import progress");
        }
    }

    private volatile Progress progress = new Progress(Stage.SELECTING, 0, 0, "Selecting source");
    private volatile boolean cancelled;
    private boolean applying, finished;

    public Progress progress() { return progress; }
    public boolean isCancelled() { return cancelled || Thread.currentThread().isInterrupted(); }

    public synchronized boolean cancel() {
        if (finished || applying || cancelled) return false;
        cancelled = true;
        progress = new Progress(Stage.CANCELLING, 0, 0, "Cancelling import");
        return true;
    }

    public void checkCancelled() throws InterruptedIOException {
        if (isCancelled()) throw new InterruptedIOException("Avatar import cancelled");
    }

    public synchronized void update(Stage stage, long completed, long total, String detail) {
        if (finished || applying || cancelled) return;
        if (stage == Stage.APPLYING || stage == Stage.COMPLETE || stage == Stage.CANCELLED
                || stage == Stage.FAILED || stage == Stage.CANCELLING)
            throw new IllegalArgumentException("Use the import lifecycle methods for terminal or publication stages");
        progress = new Progress(stage, completed, total, detail);
    }

    public synchronized void beginApply() throws InterruptedIOException {
        checkCancelled();
        if (finished || applying) throw new IllegalStateException("Import is not ready for publication");
        applying = true;
        progress = new Progress(Stage.APPLYING, 0, 0, "Applying imported avatar");
    }

    public synchronized void complete(String detail) {
        if (finished) return;
        finished = true;
        progress = cancelled ? new Progress(Stage.CANCELLED, 0, 0, "Import cancelled")
                : new Progress(Stage.COMPLETE, 1, 1, detail);
    }

    public synchronized void fail(Throwable error) {
        if (finished) return;
        finished = true;
        if (cancelled || error instanceof InterruptedIOException) {
            cancelled = true;
            progress = new Progress(Stage.CANCELLED, 0, 0, "Import cancelled");
        } else {
            progress = new Progress(Stage.FAILED, 0, 0,
                    error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        }
    }
}
