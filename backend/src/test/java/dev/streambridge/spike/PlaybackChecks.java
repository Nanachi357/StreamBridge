package dev.streambridge.spike;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.streambridge.spike.PlayedFragments.*;

/** Decode bounded groups while the browser is still collecting. Only reuse work if the
 * selected parts and every compressed packet in the published order match. */
final class PlaybackChecks implements AutoCloseable {
    private record Group(List<Part> parts, Future<Path> hashes) {}
    private final Path root;
    private final PlaybackAssembly assembly;
    private final ExecutorService pool = Executors.newFixedThreadPool(
            Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors() / 2)));
    private final AtomicInteger completed = new AtomicInteger();
    private final Batch video = new Batch(35_000), audio = new Batch(75_000);
    private int submitted;
    private volatile boolean fallback;

    PlaybackChecks(Path root, PlaybackAssembly assembly) {
        this.root = root;
        this.assembly = assembly;
    }

    private final class Batch {
        final long limit;
        final List<Part> pending = new ArrayList<>();
        final List<Group> groups = new ArrayList<>();
        long duration, bytes;
        Path init;

        Batch(long limit) { this.limit = limit; }

        void add(Part part, Path header) throws IOException {
            if (!pending.isEmpty()) {
                Part last = pending.getLast();
                if (!last.format().equals(part.format()) ||
                        Math.abs(last.start() + last.duration() - part.start()) > 1) flush();
            }
            init = header;
            pending.add(part);
            bytes += Files.size(part.path());
            duration += part.duration();
            if (duration >= limit || bytes >= 32L * 1024 * 1024) flush();
        }

        void flush() {
            if (pending.isEmpty() || fallback) return;
            if (submitted - completed.get() >= 32 || submitted >= 1024) {
                fallback = true;
                return;
            }
            String name = "check-" + (++submitted);
            Path header = init;
            List<Part> parts = List.copyOf(pending);
            pending.clear();
            duration = bytes = 0;
            groups.add(new Group(parts, pool.submit(() -> {
                try {
                    return fallback ? null : decode(name, header, parts);
                } catch (Exception unavailable) {
                    // Not every segment starts at a random access point. Recheck the
                    // whole final file if an excerpt cannot be independently decoded.
                    fallback = true;
                    return null;
                } finally {
                    completed.incrementAndGet();
                }
            })));
        }

        boolean matches(Track selected) {
            groups.sort(Comparator.comparingLong(group -> group.parts.getFirst().start()));
            return !groups.isEmpty() && groups.stream().flatMap(g -> g.parts.stream()).toList().equals(selected.parts());
        }
    }

    void add(Part part, Path header) {
        if (fallback) return;
        Format f = part.format();
        String codec = family(f.mime());
        if (!(f.video() ? codec.equals("av01") && f.mime().startsWith("video/mp4")
                : codec.equals("opus") && f.mime().startsWith("audio/webm") ||
                  codec.equals("mp4a") && f.mime().startsWith("audio/mp4"))) {
            fallback = true;
            return;
        }
        try {
            (f.video() ? video : audio).add(part, header);
        } catch (IOException unavailable) {
            fallback = true;
        }
    }

    void finish(Pair selected) {
        System.out.printf("Parallel groups finished before mux: %d/%d%n", completed.get(), submitted);
        video.flush();
        audio.flush();
        if (!video.matches(selected.video()) || !audio.matches(selected.audio())) fallback = true;
        pool.shutdown();
    }

    // An excerpt has a shorter Segment than the source. Mark only its scratch header
    // unknown-sized, retaining the original EBML field width.
    static void excerptHeader(byte[] init) throws IOException {
        for (int i = 4; i < init.length; i++) {
            if (init[i-4] != 0x18 || init[i-3] != 0x53 || init[i-2] != (byte)0x80 || init[i-1] != 0x67) continue;
            int width = Integer.numberOfLeadingZeros(init[i] & 255) - 23;
            if (width > 8 || i + width > init.length) break;
            init[i] = (byte)((1 << (9 - width)) - 1);
            Arrays.fill(init, i + 1, i + width, (byte)0xff);
            return;
        }
        throw new IOException("PLAYBACK_INVALID_FORMAT");
    }

    private Path decode(String name, Path header, List<Part> parts) throws Exception {
        Path excerpt = root.resolve(name + ".part"), hashes = root.resolve(name + ".hash");
        Format format = parts.getFirst().format();
        boolean webm = format.mime().startsWith("audio/webm");
        try {
            try (var out = Files.newOutputStream(excerpt, StandardOpenOption.CREATE_NEW)) {
                byte[] init = Files.readAllBytes(header);
                if (webm) excerptHeader(init);
                out.write(init);
                for (Part part : parts) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    Files.copy(part.path(), out);
                }
            }
            var args = new ArrayList<>(List.of("-nostdin", "-hide_banner", "-v", "error", "-xerror",
                    "-err_detect", "explode", "-threads", "2", "-filter_threads", "1", "-protocol_whitelist", "file",
                    "-f", webm ? "matroska" : "mov"));
            if (!webm) args.addAll(List.of("-enable_drefs", "0", "-use_absolute_path", "0"));
            if (format.video()) args.addAll(List.of("-hwaccel", "none", "-c:v", assembly.av1Decoder()));
            String track = format.video() ? "0:v:0" : "0:a:0";
            args.addAll(List.of("-i", excerpt.toString(), "-map", track));
            if (format.video()) args.addAll(List.of("-fps_mode", "passthrough"));
            args.addAll(List.of("-f", "null", "-", "-map", track, "-c", "copy"));
            // MP4 drops the empty AV1 temporal delimiter OBU.
            if (format.video()) args.addAll(List.of("-bsf:v", "av1_metadata=td=remove"));
            args.addAll(List.of("-f", "framehash", "-hash", "sha256", hashes.toString()));
            assembly.media(name + ".log", args);
            return hashes;
        } finally {
            Files.deleteIfExists(excerpt);
        }
    }

    boolean verify(Path file, String videoCodec) throws Exception {
        if (fallback || !videoCodec.equals("av1")) return false;
        Path result = root.resolve("final.hash");
        assembly.media("packets.log", List.of("-nostdin", "-v", "error", "-xerror", "-protocol_whitelist", "file",
                "-f", "mov", "-enable_drefs", "0", "-use_absolute_path", "0", "-i", file.toString(),
                "-map", "0:v:0", "-map", "0:a:0", "-c", "copy", "-f", "framehash", "-hash", "sha256", result.toString()));
        var expected = new ArrayList<List<Path>>();
        for (Batch batch : List.of(video, audio)) {
            var files = new ArrayList<Path>();
            for (Group group : batch.groups) {
                Path hash = group.hashes.get();
                if (hash == null) return false;
                files.add(hash);
            }
            expected.add(files);
        }
        long v = compare(result, 0, expected.getFirst());
        long a = compare(result, 1, expected.getLast());
        System.out.printf("Verified %d video and %d audio packets across %d groups.%n", v, a, submitted);
        return true;
    }

    private static String packet(BufferedReader reader, int index) throws IOException {
        for (String line; (line = reader.readLine()) != null;) {
            if (line.startsWith("#") || line.isBlank()) continue;
            String[] fields = line.split(",", 7);
            if (fields.length < 6 || !Set.of("0", "1").contains(fields[0].strip()))
                throw new IOException("PLAYBACK_INVALID_FRAGMENT");
            if (fields[0].strip().equals(Integer.toString(index))) {
                String hash = fields[5].strip();
                if (hash.length() != 64) throw new IOException("PLAYBACK_INVALID_FRAGMENT");
                return hash;
            }
        }
        return null;
    }

    static long compare(Path actual, int index, List<Path> groups) throws IOException {
        long count = 0;
        try (var output = Files.newBufferedReader(actual)) {
            for (Path group : groups) {
                long before = count;
                try (var input = Files.newBufferedReader(group)) {
                    for (String hash; (hash = packet(input, 0)) != null;) {
                        if (!hash.equals(packet(output, index))) throw new IOException("PLAYBACK_PACKET_MISMATCH");
                        count++;
                    }
                }
                if (count == before) throw new IOException("PLAYBACK_EMPTY_TRACK");
            }
            if (count == 0 || packet(output, index) != null) throw new IOException("PLAYBACK_PACKET_MISMATCH");
        }
        return count;
    }

    @Override public void close() {
        pool.shutdownNow();
        pool.close();
    }
}
