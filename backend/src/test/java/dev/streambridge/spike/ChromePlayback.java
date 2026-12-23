package dev.streambridge.spike;

import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Capture one playback in an isolated native browser profile with no debugging endpoint. */
public final class ChromePlayback {
    public static void main(String[] args) {
        boolean accelerate = args.length > 3 && args[args.length - 1].equals("--accelerate");
        int count = args.length - (accelerate ? 1 : 0);
        boolean select = count > 3 && args[count - 1].equals("--select-quality");
        if (select) count--;
        int height = 0;
        if (count > 3 && args[count - 1].startsWith("--height=")) {
            try {
                height = parseHeight(args[--count].substring("--height=".length()));
            } catch (IllegalArgumentException invalid) {
                System.err.println(invalid.getMessage());
                System.exit(2);
            }
        }
        boolean ui = count == 4 && args[3].equals("--ui");
        if ((!ui && count != 3) || (select && height == 0)) {
            System.err.println("Usage: ChromePlayback <public page URL> <media asset ID> <existing output directory> [--height=720|1080] [--select-quality] [--accelerate]");
            System.exit(2);
        }
        if (ui) listenForCancellation(Thread.currentThread());
        try {
            if (!System.getProperty("os.name").startsWith("Windows")) throw new IOException("PLAYBACK_REQUIRES_WINDOWS_CHROME");
            String tools = LauncherSettings.environment(LauncherSettings.file(), System.getenv()).get("STREAMBRIDGE_FFMPEG_DIR");
            Path saved = save(URI.create(args[0]), args[1], Path.of(args[2]), Path.of(tools), accelerate, height, select);
            if (ui) {
                UiProtocol.emit("file", saved.toString());
                UiProtocol.emit("cleanupComplete", true);
                UiProtocol.emit("terminal", "SUCCESS");
            } else {
                System.out.println("Saved " + saved);
            }
        } catch (Exception failure) {
            String code = failure.getMessage();
            if (code == null || !code.matches("[A-Z][A-Z0-9_]{1,80}")) code = "PLAYBACK_FAILED";
            if (ui) {
                UiProtocol.emit(code.equals("PLAYBACK_CLEANUP_FAILED") ? "cleanupUncertain" : "cleanupComplete", true);
                if (failure instanceof InterruptedException || failure instanceof InterruptedIOException ||
                        Thread.currentThread().isInterrupted()) {
                    UiProtocol.emit("terminal", "CANCELLED");
                    return;
                }
                UiProtocol.emit("error", code);
                UiProtocol.emit("terminal", "FAILED");
            } else {
                System.err.println(code);
            }
            System.exit(1);
        }
    }

    static int parseHeight(String value) {
        return switch (value) {
            case "auto" -> 0;
            case "720" -> 720;
            case "1080" -> 1080;
            default -> throw new IllegalArgumentException("INVALID_PLAYBACK_QUALITY");
        };
    }

    private static void listenForCancellation(Thread worker) {
        Thread.ofVirtual().name("playback-cancel").start(() -> {
            try (var input = new BufferedReader(new InputStreamReader(System.in))) {
                String line;
                while ((line = input.readLine()) != null && !line.equals("cancel")) {
                    // Ignore other UI commands. Closing the control channel also cancels the worker.
                }
            } catch (IOException ignored) {
                // Treat loss of the parent like an explicit cancellation.
            } finally {
                worker.interrupt();
            }
        });
    }

    static Path save(URI page, String asset, Path destination, Path tools, boolean accelerate, int height, boolean select) throws Exception {
        PublicWebPolicy.check(page);
        Path folder = OutputFiles.checkedDirectory(destination);
        Path root = Files.createTempDirectory(OutputFiles.workRoot(), "chrome-playback-");
        var owner = new AtomicReference<Process>();
        var shutdown = new Thread(() -> {
            stopBrowser(owner.get());
            try { clean(root); } catch (IOException ignored) { }
        });
        Runtime.getRuntime().addShutdownHook(shutdown);
        try {
            var assembly = new PlaybackAssembly(root, tools);
            Path verified;
            try (var checks = new PlaybackChecks(root, assembly)) {
                PlayedFragments fragments;
                assembly.checkContainers();
                try (var gateway = new BrowserNetworkProxy(); var pipe = new PlaybackPipe()) {
                    Process browser = openBrowser(page, root, gateway, pipe, accelerate || select);
                    owner.set(browser);
                    try (var seek = accelerate ? new PlaybackSeek(browser, height != 0) : null;
                         var quality = select ? new PlaybackQuality(browser, height, seek) : null) {
                        fragments = new PlayedFragments(asset, root, (part, init) -> {
                            checks.add(part, init);
                            if (quality != null) quality.received(part);
                            if (seek != null) seek.add(part);
                        }, height);
                        pipe.connect(browser);
                        UiProtocol.emit("phase", "NATIVE_PLAYBACK");
                        var reader = new PlaybackResponses(bytes -> {
                            var data = new HashMap<String, Long>(seek == null
                                    ? Map.of("completed", 0L, "total", 0L, "bytes", bytes) : seek.progress(bytes));
                            if (height != 0) {
                                data.put("height", (long) height);
                                data.put("targetSeen", fragments.targetSeen() ? 1L : 0L);
                                data.put("videoBeginning", fragments.videoBeginning() ? 1L : 0L);
                            }
                            UiProtocol.emit("progress", data);
                        }, seek);
                        reader.read(pipe, fragments);
                    } finally {
                        stopBrowser(browser);
                        owner.set(null);
                    }
                }
                var pair = fragments.complete();
                if (pair == null) throw new IOException("PLAYBACK_INCOMPLETE");
                System.out.printf(Locale.ROOT, "Collected video %d ms (%d parts), audio %d ms (%d parts). Verifying.%n",
                        pair.video().end(), pair.video().parts().size(), pair.audio().end(), pair.audio().parts().size());
                int parts = pair.video().parts().size() + pair.audio().parts().size();
                UiProtocol.emit("progress", Map.of("completed", parts, "total", parts, "bytes", fragments.bytes()));
                UiProtocol.emit("phase", "REMUXING");
                verified = assembly.assemble(fragments, pair, checks);
            }
            return publishVerified(root, verified, folder);
        } finally {
            boolean interrupted = Thread.interrupted();
            try {
                clean(root);
            } finally {
                try { Runtime.getRuntime().removeShutdownHook(shutdown); }
                catch (IllegalStateException shutdownStarted) { /* The hook owns cleanup during JVM shutdown. */ }
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    static Path publishVerified(Path job, Path verified, Path folder) throws IOException {
        if (!verified.equals(job.resolve("video.mp4")) || folder.startsWith(job)) throw new IOException("INVALID_OUTPUT_PATH");
        // The destination copy is still private. Finish cleaning this job before publishing.
        return OutputFiles.publish(verified, folder, Thread.currentThread()::isInterrupted, (partial, target) -> {
            // Windows may keep profile files mapped after the last browser exits.
            // Allow more time here, but keep the shorter cancellation/shutdown budget.
            clean(job, 100);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            return OutputFiles.moveCompleted(partial, target);
        });
    }

    private static Process openBrowser(URI page, Path root, BrowserNetworkProxy gateway, PlaybackPipe pipe, boolean accessibility) throws IOException {
        var args = new ArrayList<>(List.of(chrome().toString(), "--user-data-dir=" + root.resolve("profile"), "--incognito",
                "--disable-extensions", "--disable-sync", "--disable-background-mode", "--no-first-run",
                "--no-default-browser-check", "--proxy-server=" + gateway.endpoint(), "--proxy-bypass-list=<-loopback>",
                "--log-net-log=" + pipe.name, "--net-log-capture-mode=Everything"));
        args.addAll(BrowserNetworkProxy.CHROMIUM_NETWORK_ARGUMENTS);
        if ("1".equals(System.getenv("STREAMBRIDGE_PLAYBACK_MUTED_TEST"))) {
            args.addAll(List.of("--mute-audio", "--autoplay-policy=no-user-gesture-required"));
        }
        if (accessibility) args.add("--force-renderer-accessibility");
        args.add(page.toASCIIString());
        return new ProcessBuilder(args).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    private static Path chrome() throws IOException {
        for (String key : List.of("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA")) {
            String directory = System.getenv(key);
            if (directory != null) {
                Path file = Path.of(directory, "Google", "Chrome", "Application", "chrome.exe");
                if (Files.isRegularFile(file)) return file;
            }
        }
        throw new IOException("CHROME_NOT_FOUND");
    }

    private static void stopBrowser(Process browser) {
        if (browser == null) return;
        var children = browser.descendants().toList();
        browser.destroy();
        try { browser.waitFor(2, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        for (var child : children) if (child.isAlive()) child.destroyForcibly();
        if (browser.isAlive()) browser.destroyForcibly();
    }

    private static void clean(Path root) throws IOException {
        clean(root, 20);
    }

    private static void clean(Path root, int attempts) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return;
                var pass = new CleanupPass();
                Files.walkFileTree(root, pass);
                if (pass.failure != null) throw pass.failure;
                return;
            } catch (IOException failure) {
                if (attempt >= attempts) throw new IOException("PLAYBACK_CLEANUP_FAILED", failure);
                try { Thread.sleep(300); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("PLAYBACK_CLEANUP_FAILED", interrupted);
                }
            }
        }
    }

    // One busy profile file must not strand the rest of the media on disk.
    private static final class CleanupPass extends SimpleFileVisitor<Path> {
        IOException failure;

        private FileVisitResult remove(Path path) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException busy) {
                return visitFileFailed(path, busy);
            }
            return FileVisitResult.CONTINUE;
        }

        @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            return remove(file);
        }

        @Override public FileVisitResult visitFileFailed(Path file, IOException error) {
            if (failure == null) failure = error;
            return FileVisitResult.CONTINUE;
        }

        @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) {
            return error == null ? remove(dir) : visitFileFailed(dir, error);
        }
    }
}
