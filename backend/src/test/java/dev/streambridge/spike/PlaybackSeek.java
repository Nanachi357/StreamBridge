package dev.streambridge.spike;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Optional, per-job seek control. No global mouse, keyboard or foreground operations. */
final class PlaybackSeek implements AutoCloseable {
    private static final long MARGIN = 7800;
    private static final long MIN_STEP = 5400;
    // Adaptive playback can briefly match before the user finishes choosing a quality.
    private static final long QUALITY_SELECTION_MS = 16_000;
    private final Process browser;
    private final Timeline video = new Timeline(), audio = new Timeline();
    private volatile Process observer;
    private Thread thread;
    private volatile boolean closing;
    private long first = -1, ready = -1, last = -1, lastGoal, lastPosition;
    private int misses;
    private volatile int seeks;

    static final long REWIND = -1;
    private final boolean fixedQuality;
    private long rewindAt = -1;
    private int rewinds;

    PlaybackSeek(Process browser) { this(browser, false); }

    PlaybackSeek(Process browser, boolean fixedQuality) {
        this.browser = browser;
        this.fixedQuality = fixedQuality;
    }

    static final class Timeline {
        private final TreeMap<Long,Long> pending = new TreeMap<>();
        long through;
        long duration;
        boolean ambiguous;

        void add(long start, long length, long total) {
            if (duration == 0) duration = total;
            if (Math.abs(total - duration) > PlayedFragments.TRACK_END_TOLERANCE_MS) ambiguous = true;
            pending.merge(start, start + length, Math::max);
            while (!pending.isEmpty() && pending.firstKey() <= through + 1) {
                through = Math.max(through, pending.pollFirstEntry().getValue());
            }
        }
    }

    private static long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }

    void add(PlayedFragments.Part part) {
        record(part, now());
    }

    synchronized void record(PlayedFragments.Part part, long time) {
        if (first == -1) first = time;
        (part.format().video() ? video : audio).add(part.start(), part.duration(), part.format().end());
        if (thread == null && browser != null && eligible()) {
            long duration = video.duration;
            thread = Thread.ofPlatform().daemon().name("playback-slider").start(() -> observe(duration));
        }
    }

    private boolean eligible() {
        return video.duration > 120_000 && !video.ambiguous && !audio.ambiguous &&
                Math.abs(audio.duration - video.duration) <= PlayedFragments.TRACK_END_TOLERANCE_MS;
    }

    synchronized void busy() { ready = -1; }
    void advance() { readyAt(now()); }
    synchronized void readyAt(long time) { ready = time; }

    synchronized Map<String, Long> progress(long bytes) {
        return Map.of("bytes", bytes, "completed", Math.min(video.through, audio.through),
                "total", eligible() ? video.duration : 0L, "seeks", (long) seeks);
    }

    // Act just after an intact response, never beyond the common buffered prefix.
    synchronized long goal(long time, long position, long maximum) {
        if (!eligible() || closing || ready == -1 || time - ready > 190 || time - first < (fixedQuality ? QUALITY_SELECTION_MS : 2500) ||
                position < 0 || Math.abs(maximum - video.duration) >= 2000) return 0;
        // Only a real fragment starting at zero confirms a rewind. Never advance
        // over the initial low-resolution section or repeatedly fight the user.
        if (fixedQuality && video.through == 0 && !video.pending.isEmpty()) {
            if (position < 4000 || rewinds >= 3 || rewindAt >= 0 && time - rewindAt < 5000) return 0;
            rewinds++;
            rewindAt = time;
            ready = -1;
            return REWIND;
        }
        long target = Math.min(video.through, audio.through) - MARGIN;
        if (target >= maximum || target - position < MIN_STEP || target - lastGoal < 3100) return 0;
        if (last != -1) {
            if (time - last < 315 || (position == lastPosition && time - last < 950)) return 0;
            if (position < lastPosition - 1000) return 0;
            if (position < lastGoal - 3000) {
                if (misses >= 2) {
                    // Wait for genuine playback to resume before another attempt.
                    if (time - last < 8000 || position < lastPosition + 4000) return 0;
                    misses = 0;
                } else misses++;
            } else misses = 0;
        }
        lastPosition = position;
        last = time;
        lastGoal = target;
        ready = -1;
        return target;
    }

    private void observe(long duration) {
        try (var input = PlaybackSeek.class.getResourceAsStream("/spike/launcher/playback-slider.ps1")) {
            if (input == null || closing || !browser.isAlive()) return;
            String script = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
            Path shell = Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
            var builder = new ProcessBuilder(shell.toString(), "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded);
            builder.environment().put("SB_WINDOW_PID", Long.toString(browser.pid()));
            builder.environment().put("SB_DURATION_MS", Long.toString(duration));
            builder.environment().put("SB_FIXED_QUALITY", Boolean.toString(fixedQuality));
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process worker = builder.start();
            observer = worker;
            try (var lines = worker.inputReader(); var writer = worker.outputWriter()) {
                while (!closing && browser.isAlive()) {
                    String line = lines.readLine();
                    if (line == null) break;
                    if (line.equals("rewind")) {
                        System.out.println("Playback slider requested start");
                        continue;
                    }
                    if (line.equals("seek")) {
                        if (++seeks == 1) System.out.println("Playback slider active");
                        continue;
                    }
                    if (!line.matches("[0-9]{1,9} [0-9]{1,9}")) break;
                    String[] values = line.split(" ");
                    long target = goal(now(), Long.parseLong(values[0]), Long.parseLong(values[1]));
                    writer.write(Long.toString(target));
                    writer.newLine();
                    writer.flush();
                }
            } finally {
                worker.destroyForcibly();
            }
        } catch (IOException | RuntimeException unavailable) {
            // Missing accessibility, restricted PowerShell, or Chrome closed: remain passive.
        }
    }

    @Override public void close() {
        closing = true;
        Process worker = observer;
        if (worker != null) worker.destroyForcibly();
        if (thread != null) {
            try { thread.join(2000); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            System.out.println("Playback slider seeks: " + seeks);
        }
    }
}
