package dev.streambridge.spike;

import java.io.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** Assemble local, contiguous tracks. No URL from the page becomes an FFmpeg input. */
final class PlaybackAssembly {
    private final Path directory, ffmpeg, ffprobe;
    private String decoder;

    synchronized String av1Decoder() throws Exception {
        if (decoder == null) checkSoftwareDecoder();
        return decoder;
    }

    PlaybackAssembly(Path directory, Path tools) throws IOException {
        this.directory = directory;
        ffmpeg = HlsDownloadSpike.executable(tools, "ffmpeg.exe");
        ffprobe = HlsDownloadSpike.executable(tools, "ffprobe.exe");
    }

    void checkContainers() throws Exception {
        run(ffmpeg, "demuxers.txt", List.of("-hide_banner", "-demuxers"), "PLAYBACK_MEDIA_TOOLS_FAILED");
        var names = new HashSet<String>();
        for (String line : Files.readAllLines(directory.resolve("demuxers.txt"))) {
            String[] fields = line.strip().split("\\s+", 3);
            if (fields.length == 3 && fields[0].equals("D")) names.addAll(List.of(fields[1].split(",")));
        }
        if (!names.containsAll(Set.of("concat", "mov"))) throw new IOException("PLAYBACK_DEMUXERS_MISSING");
    }

    void checkSoftwareDecoder() throws Exception {
        run(ffmpeg, "decoders.txt", List.of("-hide_banner", "-decoders"), "PLAYBACK_MEDIA_TOOLS_FAILED");
        decoder = softwareDecoder(Files.readAllLines(directory.resolve("decoders.txt")));
    }

    static String softwareDecoder(List<String> lines) throws IOException {
        for (String name : List.of("libdav1d", "libaom-av1")) {
            for (String line : lines) {
                String[] columns = line.strip().split("\\s+", 3);
                if (columns.length == 3 && columns[0].startsWith("V") && columns[1].equals(name)) return name;
            }
        }
        throw new IOException("PLAYBACK_SOFTWARE_AV1_DECODER_MISSING");
    }

    void media(String log, List<String> args) throws Exception {
        run(ffmpeg, log, args, "PLAYBACK_DECODE_FAILED");
    }

    private void run(Path exe, String log, List<String> args, String errorCode) throws IOException, InterruptedException {
        var command = new ArrayList<String>();
        command.add(exe.toString());
        command.addAll(args);
        try {
            HlsDownloadSpike.runChecked(command, directory.resolve(log), 3_600_000);
        } catch (IOException failure) {
            throw new IOException(errorCode, failure);
        }
    }

    private Path join(String name, PlayedFragments.Track track, PlayedFragments source) throws Exception {
        var playlist = new ArrayList<String>();
        playlist.add("ffconcat version 1.0");
        var parts = track.parts();
        for (int from = 0; from < parts.size();) {
            var first = parts.get(from);
            int to = from + 1;
            while (to < parts.size() && parts.get(to).format().equals(first.format())) to++;
            String stem = name + "-" + from;
            Path raw = directory.resolve(stem + ".part"), normalized = directory.resolve(stem + ".mp4");
            try (var output = Files.newOutputStream(raw, StandardOpenOption.CREATE_NEW)) {
                Files.copy(source.initialization(first.format()), output);
                for (var part : parts.subList(from, to)) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    Files.copy(part.path(), output);
                }
            }
            // Concat will auto-probe only the freshly generated, single-track MP4s.
            boolean webm = first.format().mime().split(";", 2)[0].strip().endsWith("/webm");
            var args = new ArrayList<>(List.of("-nostdin", "-v", "error", "-xerror", "-protocol_whitelist", "file",
                    "-f", webm ? "matroska" : "mov"));
            if (!webm) args.addAll(List.of("-enable_drefs", "0", "-use_absolute_path", "0"));
            args.addAll(List.of("-i", raw.toString(), "-map", first.format().video() ? "0:v:0" : "0:a:0",
                    "-map_metadata", "-1", "-map_chapters", "-1", "-c", "copy", normalized.toString()));
            run(ffmpeg, "copy.log", args, "PLAYBACK_REMUX_FAILED");
            Files.delete(raw);
            playlist.add("file '" + normalized.getFileName() + "'");
            var last = parts.get(to - 1);
            long millis = last.start() + last.duration() - first.start();
            playlist.add("duration " + BigDecimal.valueOf(millis, 3).toPlainString());
            from = to;
        }
        return Files.write(directory.resolve(name + ".ffconcat"), playlist);
    }

    Path assemble(PlayedFragments fragments, PlayedFragments.Pair pair) throws Exception {
        return assemble(fragments, pair, null);
    }

    Path assemble(PlayedFragments fragments, PlayedFragments.Pair pair, PlaybackChecks checks) throws Exception {
        if (checks != null) checks.finish(pair);
        Path video = join("video", pair.video(), fragments);
        Path audio = join("audio", pair.audio(), fragments);
        Path file = directory.resolve("video.mp4");
        var args = new ArrayList<>(List.of("-nostdin", "-v", "error", "-xerror"));
        for (Path playlist : List.of(video, audio)) {
            args.addAll(List.of("-protocol_whitelist", "file", "-f", "concat", "-safe", "1", "-i", playlist.toString()));
        }
        args.addAll(List.of("-map", "0:v:0", "-map", "1:a:0", "-map_metadata", "-1", "-map_chapters", "-1",
                "-c", "copy", "-movflags", "+faststart", file.toString()));
        run(ffmpeg, "mux.log", args, "PLAYBACK_REMUX_FAILED");
        verify(file, pair.video().end(), pair.audio().end(), checks, fragments.height());
        return file;
    }

    void verify(Path file, long videoMillis, long audioMillis) throws Exception {
        verify(file, videoMillis, audioMillis, null, 0);
    }

    private void verify(Path file, long videoMillis, long audioMillis, PlaybackChecks checks, int height) throws Exception {
        UiProtocol.emit("phase", "VERIFYING");
        run(ffprobe, "streams.json", List.of("-v", "error", "-protocol_whitelist", "file", "-f", "mov",
                "-show_entries", "stream=codec_type,codec_name,start_time,duration,width,height,channels,nb_frames",
                "-of", "json", file.toString()), "PLAYBACK_PROBE_FAILED");
        var streams = JsonMapper.builder().build().readTree(Files.readString(directory.resolve("streams.json"))).path("streams");
        if (streams.size() != 2) throw new IOException("PLAYBACK_TRACK_COUNT");
        for (int i = 0; i < 2; i++) {
            var stream = streams.get(i);
            long expected = i == 0 ? videoMillis : audioMillis;
            double seconds = stream.path("duration").asDouble(-1), start = stream.path("start_time").asDouble(-1);
            if (!stream.path("codec_type").asString("").equals(i == 0 ? "video" : "audio") ||
                    !Double.isFinite(seconds) || Math.abs(1000 * seconds - expected) > 300 ||
                    !Double.isFinite(start) || Math.abs(start) > 0.3) throw new IOException("PLAYBACK_DURATION_MISMATCH");
            if (stream.path("nb_frames").asLong(0) < 1 || (i == 0
                    ? stream.path("width").asInt(0) < 1 || stream.path("height").asInt(0) < 1
                    : stream.path("channels").asInt(0) < 1)) throw new IOException("PLAYBACK_EMPTY_TRACK");
        }
        if (height != 0 && streams.get(0).path("height").asInt(0) != height)
            throw new IOException("PLAYBACK_QUALITY_MISMATCH");
        if (checks != null && checks.verify(file, streams.get(0).path("codec_name").asString(""))) return;
        var decode = new ArrayList<>(List.of("-nostdin", "-v", "error", "-xerror", "-err_detect", "explode",
                "-hwaccel", "none"));
        if (streams.get(0).path("codec_name").asString("").equals("av1")) {
            decode.addAll(List.of("-c:v", av1Decoder()));
        }
        decode.addAll(List.of("-threads", "3", "-protocol_whitelist", "file", "-f", "mov", "-i", file.toString(),
                "-map", "0:v:0", "-map", "0:a:0", "-f", "null", "-"));
        run(ffmpeg, "decode.log", decode, "PLAYBACK_DECODE_FAILED");
    }
}
