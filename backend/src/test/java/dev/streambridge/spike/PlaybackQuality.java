package dev.streambridge.spike;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** One bounded menu attempt. Only the received MP4 descriptions qualify media for assembly. */
final class PlaybackQuality implements AutoCloseable {
    // Only an explicit read-back of the fixed setting produces this exit status.
    private static final int CONFIRMED = 17;
    private final Process browser;
    private final int height;
    private final PlaybackSeek seek;
    private Thread thread;
    private volatile boolean closed;

    PlaybackQuality(Process browser, int height, PlaybackSeek seek) {
        this.browser = browser;
        this.height = height;
        this.seek = seek;
    }

    // The requested rendition may not have arrived yet. Match the slider to this asset's audio.
    void received(PlayedFragments.Part part) {
        if (thread != null || closed || part.format().video()) return;
        long duration = part.format().end();
        if (seek != null) seek.selectingQuality(true);
        UiProtocol.emit("qualitySelection", "SELECTING");
        thread = Thread.ofPlatform().daemon().name("playback-quality").start(() -> attempt(duration));
    }

    private void attempt(long duration) {
        boolean confirmed = false;
        Process worker = null;
        try {
            if (duration <= 0 || closed || !browser.isAlive()) return;
            var command = PlaybackWindow.command("quality", browser.pid(), duration);
            command.environment().put("SB_QUALITY", Integer.toString(height));
            worker = command.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            confirmed = worker.waitFor(25, TimeUnit.SECONDS) && worker.exitValue() == CONFIRMED;
        } catch (IOException | RuntimeException unavailable) {
            // Accessibility, policy or browser failure must not interrupt collection.
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        } finally {
            if (worker != null && worker.isAlive()) worker.destroyForcibly();
            if (seek != null) seek.selectingQuality(false);
            if (!closed) UiProtocol.emit("qualitySelection", confirmed ? "SELECTED" : "MANUAL");
        }
    }

    @Override public void close() {
        closed = true;
        if (thread == null) return;
        thread.interrupt();
        try { thread.join(2000); }
        catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); }
    }
}
