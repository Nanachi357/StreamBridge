package dev.streambridge.spike;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static dev.streambridge.spike.SabrTransferTest.*;

/** Native playback consumes only completed responses from the browser, with no replay client. */
class ChromePlaybackTest {
    @TempDir Path temp;

    private static byte[] format(int id, boolean video, int duration) {
        String mime = video ? "video/mp4; codecs=\"av01.0.01M.08\"" : "audio/mp4; codecs=\"mp4a.40.2\"";
        return format(id, mime, duration);
    }

    private static byte[] format(int id, String mime, int duration) {
        return part(42, concat(field(1, text("own-video")), field(2, number(1, id)),
                number(3, duration), field(5, text(mime))));
    }

    private static byte[] box(String name, byte[] bytes) {
        return ByteBuffer.allocate(8 + bytes.length).putInt(8 + bytes.length).put(text(name)).put(bytes).array();
    }

    private static byte[] videoInit(String codec, int height) {
        byte[] visual = ByteBuffer.allocate(78).putShort(24, (short) 1280).putShort(26, (short) height).array();
        byte[] box = box("stsd", concat(ByteBuffer.allocate(8).putInt(4, 1).array(), box(codec, visual)));
        for (String type : List.of("stbl", "minf", "mdia", "trak", "moov")) box = box(type, box);
        return concat(box("ftyp", new byte[8]), box);
    }

    @Test void strictQualityRequiresTheSelectedBeginningAndDoesNotStageOtherResolutions() throws Exception {
        for (int height : List.of(720, 1080)) {
            var seen = new ArrayList<PlayedFragments.Part>();
            var source = new PlayedFragments("own-video", Files.createTempDirectory(temp,"quality"),
                    (part, init) -> seen.add(part), height);
            byte[] media = {5};
            source.accept(concat(format(1,true,6000),format(2,true,6000),format(3,false,6000),
                    segment(1,0,videoInit("av01",360)),segment(1,1,media),segment(2,1,media)));
            assertEquals(0,source.bytes());
            assertFalse(source.targetSeen());
            source.accept(concat(segment(2,0,videoInit("av01",height)),segment(2,2,media),segment(2,3,media),
                    segment(3,0,media),segment(3,1,media),segment(3,2,media),segment(3,3,media)));
            assertTrue(source.targetSeen());
            assertFalse(source.videoBeginning());
            assertNull(source.complete());
            assertEquals(5,seen.size());
            source.accept(segment(2,1,media));
            assertTrue(source.videoBeginning());
            var pair = source.complete();
            assertNotNull(pair);
            assertEquals(List.of(0L,2000L,4000L),pair.video().parts().stream().map(PlayedFragments.Part::start).toList());
            assertEquals(1,pair.video().parts().stream().map(PlayedFragments.Part::format).distinct().count());
            assertEquals(3,pair.audio().parts().size());
        }
    }

    @Test void fixedQualityCannotFillMiddleGapWithALowerRenditionOrIgnoreRefusal() throws Exception {
        var source = new PlayedFragments("own-video", temp, (p,i) -> {}, 1080);
        byte[] media = {3};
        source.accept(concat(format(1,true,6000),format(2,true,6000),format(3,false,6000),
                segment(1,0,videoInit("av01",720)),segment(2,0,videoInit("av01",1080)),segment(3,0,media),
                segment(2,1,media),segment(1,2,media),segment(2,3,media),
                segment(3,1,media),segment(3,2,media),segment(3,3,media)));
        assertNull(source.complete());
        assertEquals("PLAYBACK_FORMAT_CHANGED",assertThrows(IOException.class,
                () -> source.accept(segment(2,0,videoInit("av01",360)))).getMessage());
        assertThrows(SabrWire.Rejected.class, () -> source.accept(concat(segment(1,1,media), part(44,new byte[0]))));
        assertThrows(IOException.class, () -> source.accept(part(12,new byte[0])));
        assertNull(source.complete());
    }

    @Test void heightRequiresAStructuredClearVisualSampleDescription() {
        byte[] valid = videoInit("av01",720);
        assertEquals(720,SabrMp4.videoHeight(valid));
        assertEquals(1080,SabrMp4.videoHeight(videoInit("avc1",1080)));
        for (byte[] invalid : List.of(box("free",valid), Arrays.copyOf(valid, valid.length - 1),
                videoInit("av01",0),videoInit("mp4a",720),videoInit("encv",720),
                concat(valid,box("pssh",new byte[3])),concat(valid,valid))) {
            assertThrows(SabrWire.Rejected.class, () -> SabrMp4.videoHeight(invalid));
        }
    }

    @Test void requiresIndependentCompleteTimelinesAndAcceptsContinuousVideoSwitch() throws Exception {
        var fragments = new PlayedFragments("own-video", temp);
        byte[] init = {1}, payload = {2,3};
        fragments.accept(concat(format(1,true,6000), format(2,true,6000), format(3,false,6000),
                segment(1,0,init), segment(2,0,init), segment(3,0,init),
                segment(1,1,payload), segment(2,3,payload), segment(3,1,payload), segment(3,2,payload)));
        assertNull(fragments.complete());
        fragments.accept(segment(2,2,payload));
        assertNull(fragments.complete(), "audio tail missing");
        fragments.accept(segment(3,3,payload));
        var pair = fragments.complete();
        assertNotNull(pair);
        assertEquals(6000,pair.video().end());
        assertEquals(3,pair.audio().parts().size());
        long size = fragments.bytes();
        fragments.accept(segment(2,3,payload));
        assertEquals(size,fragments.bytes());
        assertThrows(IOException.class, () -> fragments.accept(segment(2,3,new byte[]{4,5})));
    }

    @Test void refusalsAndTruncationCannotPublishAFile() throws Exception {
        var fragments = new PlayedFragments("own-video", temp);
        var refusal = assertThrows(SabrWire.Rejected.class,
                () -> fragments.accept(concat(format(1,true,2000),part(58,number(1,3)))));
        assertEquals("SABR_SERVER_REFUSED", refusal.getMessage());
        fragments.accept(format(1,true,2000));
        byte[] incomplete = segment(1,0,new byte[]{4,5});
        assertThrows(IOException.class, () -> fragments.accept(Arrays.copyOf(incomplete,incomplete.length-3)));
        assertThrows(IOException.class, () -> fragments.accept(part(12,new byte[0])));
        assertNull(fragments.complete());
        assertEquals(0,fragments.bytes());
    }

    private static final String HEADER = """
            {"constants":{"logEventTypes":{"HTTP_TRANSACTION_READ_RESPONSE_HEADERS":1,"URL_REQUEST_JOB_FILTERED_BYTES_READ":2,"REQUEST_ALIVE":3},"logSourceType":{"URL_REQUEST":9}},
            "events":[
            """;

    private static String response(int id, String mime, byte[] body) {
        String source = "\"source\":{\"id\":" + id + ",\"type\":9},\"type\":";
        return "{\"params\":{\"headers\":[\"HTTP/1.1 200 OK\",\"content-type: " + mime + "\"]}," + source + "1},\n"
                + "{\"params\":{\"byte_count\":" + body.length + ",\"bytes\":\""
                + Base64.getEncoder().encodeToString(body) + "\"}," + source + "2},\n"
                + "{\"phase\":2," + source + "3},\n";
    }

    @Test void filtersBeforePersistingAndHandlesChunkedInputWithoutAnEventFile() throws Exception {
        byte[] unrelated = text("private response - must never be saved");
        byte[] video = concat(format(1,true,2000),segment(1,0,new byte[]{1}),segment(1,1,new byte[]{2}));
        byte[] audio = concat(format(2,false,2000),segment(2,0,new byte[]{3}),segment(2,1,new byte[]{4}));
        String stream = HEADER + response(123,"text/html",unrelated) +
                response(9,"application/vnd.yt-ump",video) + response(11,"application/vnd.yt-ump",audio);
        var bytes = new ByteArrayInputStream(text(stream)) {
            @Override public int read(byte[] b, int off, int len) { return super.read(b, off, Math.min(len,7)); }
        };
        var fragments = new PlayedFragments("own-video",temp);
        var totals = new ArrayList<Long>();
        new PlaybackResponses(totals::add).read(bytes,fragments);
        assertNotNull(fragments.complete());
        assertEquals(List.of(2L,4L),totals);
        try (var files = Files.list(temp)) {
            var stored = files.toList();
            assertEquals(4,stored.size());
            for (Path f : stored) {
                assertTrue(f.getFileName().toString().startsWith("part-"));
                assertEquals(1,Files.size(f));
            }
        }
    }

    @Test void typedDenialStopsCaptureWhileAnUnrelatedHttpErrorIsIgnored() throws Exception {
        var fragments = new PlayedFragments("own-video",temp);
        String event = response(1,"application/vnd.yt-ump",new byte[0]).replace("200 OK","403 Forbidden");
        var failure = assertThrows(IOException.class, () -> new PlaybackResponses().read(
                new ByteArrayInputStream(text(HEADER + event)),fragments));
        assertEquals("SABR_SERVER_REFUSED",failure.getMessage());
        var unrelated = assertThrows(IOException.class, () -> new PlaybackResponses().read(
                new ByteArrayInputStream(text(HEADER + event.replace("application/vnd.yt-ump","text/html"))),fragments));
        assertEquals("PLAYBACK_CLOSED_BEFORE_COMPLETE",unrelated.getMessage());
        assertEquals(0,fragments.bytes());
    }

    @Test void differentAssetAndEarlyBrowserCloseLeaveNoSavedMedia() throws Exception {
        byte[] body = concat(format(1,true,2000),segment(1,0,new byte[]{1}),segment(1,1,new byte[]{2}));
        var fragments = new PlayedFragments("another-video",temp);
        var failure = assertThrows(IOException.class, () -> new PlaybackResponses().read(
                new ByteArrayInputStream(text(HEADER + response(1,"application/vnd.yt-ump",body))),fragments));
        assertEquals("PLAYBACK_CLOSED_BEFORE_COMPLETE",failure.getMessage());
        assertEquals(0,fragments.bytes());
    }

    @Test void publicationPreservesExistingFileAndCleansOnlyTheJobDirectory() throws Exception {
        Path job = Files.createDirectory(temp.resolve("job")), output = Files.createDirectory(temp.resolve("out"));
        Files.writeString(job.resolve("part-1"),"temporary fragment");
        Files.writeString(output.resolve("video.mp4"),"existing");
        Path saved = ChromePlayback.publishVerified(job,Files.writeString(job.resolve("video.mp4"),"completed"),output);
        assertEquals(output.toRealPath().resolve("video (1).mp4"),saved);
        assertEquals("completed",Files.readString(saved));
        assertEquals("existing",Files.readString(output.resolve("video.mp4")));
        assertFalse(Files.exists(job));
    }

    @Test void lockedProfileDoesNotBlockMediaCleanupOrPublishPrematurely() throws Exception {
        if (!System.getProperty("os.name").startsWith("Windows")) return;
        Path job = Files.createDirectory(temp.resolve("job")), output = Files.createDirectory(temp.resolve("out"));
        Path busy = Files.createFile(Files.createDirectory(job.resolve("profile")).resolve("metrics"));
        Path verified = Files.writeString(job.resolve("video.mp4"), "complete");
        try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.Future<Path> publication;
            try (var lock = Files.newByteChannel(busy, StandardOpenOption.READ,
                    com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                publication = workers.submit(() -> ChromePlayback.publishVerified(job, verified, output));
                long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
                while (Files.exists(verified) && System.nanoTime() < until) Thread.sleep(25);
                assertFalse(Files.exists(verified), "remove unlocked media even while profile is locked");
                assertTrue(Files.exists(busy));
                assertFalse(publication.isDone());
                assertFalse(Files.exists(output.resolve("video.mp4")));
            }
            Path published = publication.get(8, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals("complete", Files.readString(published));
            assertFalse(Files.exists(job));
        }
    }

    @Test void hardwareOnlyAv1EntriesDoNotQualifyAsASoftwareDecoder() throws Exception {
        var hardware = List.of(" V....D av1 AV1", " V..... av1_cuvid AV1 hardware decoder", " V..... av1_qsv AV1");
        var failure = assertThrows(IOException.class, () -> PlaybackAssembly.softwareDecoder(hardware));
        assertEquals("PLAYBACK_SOFTWARE_AV1_DECODER_MISSING", failure.getMessage());
        assertEquals("libdav1d", PlaybackAssembly.softwareDecoder(List.of(" V....D libaom-av1 AV1", " V..... libdav1d AV1")));
        assertEquals("libaom-av1", PlaybackAssembly.softwareDecoder(List.of(" V....D libaom-av1 AV1")));
    }

    @Test void frameRateSwitchCanChangeDeclaredEndButCannotBridgeAMissingSegment() throws Exception {
        byte[] init = {1}, data = {2};
        var fragments = new PlayedFragments("own-video",temp);
        fragments.accept(concat(format(1,true,6017),format(2,true,6000),format(3,false,6000),
                segment(1,0,init),segment(2,0,init),segment(3,0,init),segment(1,1,data),segment(2,3,data),
                segment(3,1,data),segment(3,2,data),segment(3,3,data)));
        assertNull(fragments.complete());
        fragments.accept(segment(2,2,data));
        var pair = fragments.complete();
        assertNotNull(pair);
        assertEquals(6000,pair.video().end());
        assertEquals(List.of(0L,2000L,4000L),pair.video().parts().stream().map(PlayedFragments.Part::start).toList());
    }

    @Test void spontaneousAudioSwitchDoesNotMixTracksOrHideACompleteOne() throws Exception {
        var fragments = new PlayedFragments("own-video",temp);
        byte[] init = {1}, data = {2};
        fragments.accept(concat(format(1,true,4000),format(2,false,4000),format(3,false,4000),
                segment(1,0,init),segment(2,0,init),segment(3,0,init),segment(1,1,data),segment(1,2,data),
                segment(2,1,data),segment(3,2,data)));
        assertNull(fragments.complete());
        fragments.accept(segment(3,1,data));
        var pair = fragments.complete();
        assertNotNull(pair);
        assertEquals(pair.audio().parts().getFirst().format(),pair.audio().parts().getLast().format());
    }

    @ParameterizedTest(name = "AV1 playback with {0}")
    @ValueSource(strings = {"aac", "opus"})
    void softwareDecodesAnOwnedAv1VideoWithAnIndependentlyReceivedAudioTrack(String audio) throws Exception {
        String runtime = System.getenv("STREAMBRIDGE_FFMPEG_DIR");
        assumeTrue(runtime != null, "requires FFmpeg media tools");
        Path generator = Path.of(System.getenv().getOrDefault("STREAMBRIDGE_FIXTURE_FFMPEG_DIR", runtime));
        var assembly = new PlaybackAssembly(temp, Path.of(runtime));
        assembly.checkContainers();
        assembly.checkSoftwareDecoder();
        Path file;
        try (var checks = new PlaybackChecks(temp, assembly)) {
            var fragments = new PlayedFragments("own-video",temp,checks::add);
            generateTracks(generator, audio, fragments);
            file = assembly.assemble(fragments,fragments.complete(),checks);
        }
        assertTrue(Files.exists(temp.resolve("final.hash")));
        assertFalse(Files.exists(temp.resolve("decode.log")), "both grouped decodes should match the final MP4");
        assembly.verify(file,2000,2000);
        assertTrue(Files.exists(temp.resolve("decode.log")));
        assertTrue(Files.size(file)>100);
        assertTrue(Files.readString(temp.resolve("streams.json")).contains("\"av1\""));
        assertTrue(Files.readString(temp.resolve("streams.json")).contains("\"" + audio + "\""));
        var missingAudio = assertThrows(IOException.class, () -> assembly.verify(temp.resolve("fixture-1.mp4"),2000,2000));
        assertEquals("PLAYBACK_TRACK_COUNT",missingAudio.getMessage());
    }

    private void generateTracks(Path generator, String audio, PlayedFragments fragments) throws Exception {
        for (int id : List.of(1,2)) {
            boolean video = id == 1;
            if (!video && audio.equals("opus")) {
                Path webm = temp.resolve("audio.webm");
                HlsDownloadSpike.runChecked(List.of(generator.resolve("ffmpeg.exe").toString(), "-nostdin", "-v", "error",
                        "-f", "lavfi", "-i", "sine=frequency=523:sample_rate=48000", "-t", "2", "-c:a", "libopus",
                        "-live", "1", webm.toString()), temp.resolve("generate.log"), 30_000);
                byte[] media = Files.readAllBytes(webm);
                // A live WebM fixture has no seek index referencing the first Cluster.
                var bytes = ByteBuffer.wrap(media);
                int split = 0;
                while (split <= media.length - 4 && bytes.getInt(split) != 0x1f43b675) split++;
                assertTrue(split > 0 && split <= media.length - 4, "missing WebM Cluster");
                fragments.accept(concat(format(id, "audio/webm; codecs=\"opus\"", 2000),
                        segment(id,0,Arrays.copyOf(media,split)), segment(id,1,Arrays.copyOfRange(media,split,media.length))));
                continue;
            }
            Path file = temp.resolve("fixture-" + id + ".mp4");
            var command = new ArrayList<>(List.of(generator.resolve("ffmpeg.exe").toString(),"-nostdin","-v","error",
                    "-f","lavfi","-i",video ? "testsrc2=size=64x48:rate=5" : "sine=frequency=523:sample_rate=48000",
                    "-t","2"));
            command.addAll(video ? List.of("-c:v","libaom-av1","-cpu-used","8","-g","30") : List.of("-c:a","aac"));
            command.addAll(List.of("-movflags","+empty_moov+frag_keyframe+default_base_moof",file.toString()));
            HlsDownloadSpike.runChecked(command,temp.resolve("generate.log"),30000);
            byte[] media = Files.readAllBytes(file);
            var boxes = ByteBuffer.wrap(media);
            int split = -1;
            while (boxes.remaining() >= 8) {
                int offset = boxes.position(), size = boxes.getInt(), type = boxes.getInt();
                assertTrue(size >= 8 && size <= media.length-offset);
                if (type == 0x6d6f6f66) { split=offset; break; } // moof
                boxes.position(offset+size);
            }
            assertTrue(split > 0);
            if (video) assertEquals(48, SabrMp4.videoHeight(Arrays.copyOf(media, split)));
            fragments.accept(concat(format(id,video,2000),segment(id,0,Arrays.copyOf(media,split)),
                    segment(id,1,Arrays.copyOfRange(media,split,media.length))));
        }
    }
}
