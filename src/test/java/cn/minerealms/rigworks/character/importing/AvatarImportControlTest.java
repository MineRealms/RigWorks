package cn.minerealms.rigworks.character.importing;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static cn.minerealms.rigworks.character.importing.AvatarImportControl.Stage.*;
import static org.junit.jupiter.api.Assertions.*;

class AvatarImportControlTest {
    @Test void cancellationStopsPublicationAndRemainsTerminal() {
        var control = new AvatarImportControl();
        control.update(READING, 3, 8, "Reading source");
        assertTrue(control.cancel());
        assertFalse(control.cancel());
        assertEquals(CANCELLING, control.progress().stage());
        assertThrows(InterruptedIOException.class, control::checkCancelled);
        assertThrows(InterruptedIOException.class, control::beginApply);
        control.update(PREPARING, 8, 8, "Too late");
        assertEquals(CANCELLING, control.progress().stage());
        control.complete("Cancelled selection");
        assertEquals(CANCELLED, control.progress().stage());
        control.fail(new IOException("A late worker error"));
        assertEquals(CANCELLED, control.progress().stage());
    }

    @Test void publicationBoundaryRefusesLaterCancellation() throws Exception {
        var control = new AvatarImportControl();
        control.update(PREPARING, 1, 1, "Prepared");
        control.beginApply();
        assertEquals(APPLYING, control.progress().stage());
        assertFalse(control.cancel());
        assertFalse(control.isCancelled());
        assertThrows(IllegalStateException.class, control::beginApply);
        control.complete("Applied");
        assertEquals(COMPLETE, control.progress().stage());
        assertEquals(1, control.progress().completed());
        assertFalse(control.cancel());
        assertThrows(IllegalStateException.class, control::beginApply);
    }

    @Test void cancelAndPublicationHaveExactlyOneWinner() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        try {
            for (int attempt = 0; attempt < 24; attempt++) {
                var control = new AvatarImportControl();
                var gate = new CountDownLatch(1);
                var cancel = executor.submit(() -> {
                    assertTrue(gate.await(5, TimeUnit.SECONDS));
                    return control.cancel();
                });
                var apply = executor.submit(() -> {
                    assertTrue(gate.await(5, TimeUnit.SECONDS));
                    try { control.beginApply(); return true; }
                    catch (InterruptedIOException cancelled) { return false; }
                });
                gate.countDown();
                boolean cancelled = cancel.get(5, TimeUnit.SECONDS);
                assertNotEquals(cancelled, apply.get(5, TimeUnit.SECONDS));
                assertEquals(cancelled ? CANCELLING : APPLYING, control.progress().stage());
                control.complete("Finished");
                assertEquals(cancelled ? CANCELLED : COMPLETE, control.progress().stage());
            }
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test void firstTerminalResultWinsAndRejectsLaterUpdates() {
        var complete = new AvatarImportControl();
        complete.complete("Done");
        var finalProgress = complete.progress();
        complete.fail(new IOException("Late failure"));
        complete.complete("Another result");
        complete.update(READING, 0, 10, "Late progress");
        assertSame(finalProgress, complete.progress());

        var failed = new AvatarImportControl();
        failed.fail(new IOException("Broken source"));
        assertEquals(FAILED, failed.progress().stage());
        assertEquals("Broken source", failed.progress().detail());
        failed.complete("Too late");
        assertEquals(FAILED, failed.progress().stage());
        assertFalse(failed.cancel());
    }

    @Test void interruptionBecomesCancellationAndDoesNotLeakTheTestThreadFlag() {
        var control = new AvatarImportControl();
        try {
            Thread.currentThread().interrupt();
            assertTrue(control.isCancelled());
            var failure = assertThrows(InterruptedIOException.class, control::beginApply);
            control.fail(failure);
            assertEquals(CANCELLED, control.progress().stage());
        } finally {
            Thread.interrupted();
        }
        assertTrue(control.isCancelled());
    }

    @Test void anonymousErrorsKeepAUsefulFailureDescription() {
        var control = new AvatarImportControl();
        control.fail(new IOException());
        assertEquals(FAILED, control.progress().stage());
        assertEquals("IOException", control.progress().detail());
    }

    @Test void progressCannotForgeLifecycleStagesOrInvalidCounters() {
        for (var stage : new AvatarImportControl.Stage[]{APPLYING, COMPLETE, FAILED, CANCELLING, CANCELLED}) {
            var control = new AvatarImportControl();
            assertThrows(IllegalArgumentException.class, () -> control.update(stage, 0, 0, "Invalid lifecycle update"));
            assertEquals(SELECTING, control.progress().stage());
        }
        assertThrows(IllegalArgumentException.class, () -> new AvatarImportControl.Progress(READING, -1, 0, "bad"));
        assertThrows(IllegalArgumentException.class, () -> new AvatarImportControl.Progress(READING, 1, -1, "bad"));
        assertThrows(IllegalArgumentException.class, () -> new AvatarImportControl.Progress(READING, 2, 1, "bad"));
        assertDoesNotThrow(() -> new AvatarImportControl.Progress(ANALYZING, 10, 0, "Unknown total"));
    }
}
