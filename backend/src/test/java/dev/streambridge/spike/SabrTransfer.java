package dev.streambridge.spike;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;

/** Stateless, finite rendition; each POST starts at the next contiguous media timestamp. */
final class SabrTransfer {
    private static final int MAX_REPLY = 8 * 1024 * 1024;
    private static final long MAX_BYTES = 512L * 1024 * 1024;
    private static final BoundedResourceFetcher.Limits LIMITS = new BoundedResourceFetcher.Limits(
            MAX_REPLY, 0, Duration.ofSeconds(20), Duration.ofSeconds(5), Duration.ofSeconds(8));

    static RealHlsSampleProbe.Result run(HlsTransferPlan plan, String resolution, Path report, Path tools,
                                         BoundedResourceFetcher transport, Predicate<DownloadReview> approval,
                                         TransferFeedback feedback) {
        Path raw = null, partial = null;
        boolean safeToClean = true;
        try {
            var format = plan.sabr();
            var review = new DownloadReview(format.segments(), BigDecimal.valueOf(format.durationMs(), 3), null, 0);
            checkCancelled(feedback);
            if (!approval.test(review)) return RealHlsSampleProbe.Result.CANCELLED;
            Path ffmpeg = HlsDownloadSpike.executable(tools, "ffmpeg.exe");
            Path ffprobe = HlsDownloadSpike.executable(tools, "ffprobe.exe");
            Path directory = Files.createTempDirectory(report, "download-");
            raw = directory.resolve("stream.part");
            partial = directory.resolve("video.part");
            long time = 0, bytes = 0;
            int nextSequence = 0;
            var requests = new BoundedResourceFetcher.RequestBudget(format.segments());
            long started = System.nanoTime();
            feedback.phase("FETCHING");
            try (var output = Files.newOutputStream(raw)) {
                while (nextSequence <= format.segments()) {
                    checkCancelled(feedback);
                    if (System.nanoTime() - started > Duration.ofHours(1).toNanos()) throw invalid();
                    var resource = transport.fetchSabr(plan.choice().media(), LIMITS, requests, format.itag(), time);
                    bytes += resource.size();
                    if (bytes > MAX_BYTES) throw new SabrWire.Rejected("SABR_SIZE_LIMIT");
                    var response = SabrWire.read(resource.bytes(), format);
                    long previousTime = time;
                    for (var segment : response.segments()) {
                        if (segment.sequence() != nextSequence || nextSequence > format.segments()
                                || segment.init() != (nextSequence == 0)) throw invalid();
                        SabrMp4.check(segment.bytes(), segment.init());
                        if (!segment.init()) {
                            if (segment.start() != time || segment.duration() <= 0
                                    || segment.duration() > format.durationMs() - time) throw invalid();
                            time += segment.duration();
                        }
                        output.write(segment.bytes());
                        nextSequence++;
                    }
                    if (previousTime == time) throw invalid();
                    feedback.progress(nextSequence-1, format.segments(), bytes);
                }
            }
            if (time != format.durationMs()) throw invalid();
            checkCancelled(feedback);
            feedback.phase("REMUXING");
            // A flat MP4 edit list can trim AAC padding differently from the fragmented source.
            HlsDownloadSpike.runChecked(List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-xerror",
                    "-protocol_whitelist", "file", "-f", "mov", "-i", raw.toString(), "-map", "0:v:0",
                    "-map", "0:a:0", "-c", "copy", "-movflags", "+empty_moov+frag_keyframe+default_base_moof", "-f", "mp4", partial.toString()),
                    directory.resolve("remux.log"), 60000);
            checkCancelled(feedback);
            feedback.phase("VERIFYING");
            HlsDownloadSpike.runChecked(List.of(ffmpeg.toString(), "-nostdin", "-v", "error", "-xerror",
                    "-err_detect", "explode", "-protocol_whitelist", "file", "-f", "mov", "-i", partial.toString(),
                    "-map", "0:v:0", "-map", "0:a:0", "-f", "null", "-"), directory.resolve("decode.log"), 120000);
            Path probe = directory.resolve("output-probe.log");
            HlsDownloadSpike.runChecked(List.of(ffprobe.toString(), "-v", "error", "-protocol_whitelist", "file",
                    "-f", "mov", "-show_entries", "stream=width,height,duration,codec_type",
                    "-of", "default=noprint_wrappers=1", partial.toString()), probe, 10000);
            var streams = Files.readAllLines(probe);
            MediaResolution.verify(resolution, streams);
            var durations = streams.stream().filter(line -> line.startsWith("duration=")).toList();
            if (!streams.contains("codec_type=audio") || !streams.contains("codec_type=video") || durations.size()!=2)
                throw invalid();
            for (String line : durations) {
                double seconds = Double.parseDouble(line.substring("duration=".length()));
                if (!Double.isFinite(seconds) || Math.abs(seconds*1000-time)>100) throw invalid();
            }
            checkCancelled(feedback);
            Path result = Files.move(partial, directory.resolve("video.mp4"));
            feedback.file(result);
            return RealHlsSampleProbe.Result.SUCCESS;
        } catch (Exception failure) {
            safeToClean = !(failure instanceof FfmpegTransfer.ProcessNotStoppedException);
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (Thread.currentThread().isInterrupted() || feedback.cancelled()) return RealHlsSampleProbe.Result.CANCELLED;
            String code = failure instanceof BoundedResourceFetcher.FetchException fetch ? fetch.diagnosticCode()
                    : failure instanceof SabrWire.Rejected rejected ? rejected.getMessage()
                    : failure instanceof MediaResolution.Mismatch ? "MEDIA_RESOLUTION_MISMATCH" : "SABR_TRANSFER_FAILED";
            feedback.failure(code);
            return RealHlsSampleProbe.Result.FAILED;
        } finally {
            if (safeToClean) {
                for (Path path : new Path[]{raw, partial}) {
                    try { if (path != null) Files.deleteIfExists(path); }
                    catch (IOException failure) { safeToClean = false; }
                }
            }
            if (safeToClean) feedback.cleanupComplete(); else feedback.cleanupUncertain();
        }
    }

    private static void checkCancelled(TransferFeedback feedback) throws InterruptedException {
        if (feedback.cancelled() || Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }
    private static SabrWire.Rejected invalid() { return new SabrWire.Rejected("SABR_UNSUPPORTED_RESPONSE"); }

}
