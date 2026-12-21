package dev.streambridge.spike;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static dev.streambridge.spike.SabrTransferTest.*;

/** Native playback consumes only completed responses from the browser, with no replay client. */
class ChromePlaybackTest {
    @TempDir Path temp;

    private static byte[] format(int id, boolean video, int duration) {
        String mime = video ? "video/mp4; codecs=\"av01.0.01M.08\"" : "audio/mp4; codecs=\"mp4a.40.2\"";
        return part(42, concat(field(1, text("own-video")), field(2, number(1, id)),
                number(3, duration), field(5, text(mime))));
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

}
