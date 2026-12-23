package dev.streambridge.spike;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static dev.streambridge.spike.SabrTransferTest.*;

class PlaybackSeekTest {
    @TempDir Path root;

    private static PlayedFragments.Part piece(boolean video, long start, long duration) {
        var format = new PlayedFragments.Format(video ? "1" : "2", video ? "video/mp4" : "audio/webm", 300_000);
        return new PlayedFragments.Part(format, start, duration, Path.of("piece"));
    }

    @Test void menuSelectionBlocksBothForwardSeeksAndRewinds() {
        for (int start : List.of(0, 10_000)) {
            var seek = new PlaybackSeek(null, true);
            seek.record(piece(true, start, 50_000), 0);
            seek.record(piece(false, 0, 60_000), 0);
            seek.selectingQuality(true);
            seek.readyAt(20_000);
            assertEquals(0, seek.goal(20_001, 15_000, 300_000));
            seek.selectingQuality(false);
            long now = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
            seek.readyAt(now);
            assertEquals(0, seek.goal(now, 15_000, 300_000));
            long resumed = Math.max(40_000, now + 3000);
            seek.readyAt(resumed);
            assertEquals(start == 0 ? 42_200 : PlaybackSeek.REWIND, seek.goal(resumed, 15_000, 300_000));
        }
    }

    @Test void waitsForBothTracksAndNeverSkipsAnUnfilledGap() {
        var seek = new PlaybackSeek(null);
        seek.record(piece(true, 0, 60_000), 0);
        seek.readyAt(3000);
        assertEquals(0, seek.goal(3010, 0, 300_000));
        seek.record(piece(false, 0, 10_000), 3000);
        seek.record(piece(false, 10_002, 40_000), 3000);
        assertEquals(0, seek.goal(3020, 0, 300_000));
        seek.record(piece(false, 10_000, 2), 3030);
        assertEquals(42_202, seek.goal(3040, 0, 300_000));
        assertEquals(0, seek.goal(3050, 0, 300_000));
    }

    @Test void noSeekDuringActiveRequestOrAfterStaleSignalOrOnUnrelatedSlider() {
        var seek = new PlaybackSeek(null);
        for (boolean video : List.of(true, false)) seek.record(piece(video, 0, 60_000), 0);
        seek.readyAt(2000);
        assertEquals(0, seek.goal(2050, 2000, 300_000));
        seek.readyAt(3000);
        assertEquals(0, seek.goal(3010, 2000, 100_000));
        assertEquals(0, seek.goal(3191, 2000, 300_000));
        seek.readyAt(3300);
        seek.busy();
        assertEquals(0, seek.goal(3310, 2000, 300_000));
        seek.readyAt(3500);
        assertEquals(0, seek.goal(3550, 55_000, 300_000));
        assertEquals(52_200, seek.goal(3560, 2000, 300_000));
        seek.close();
        for (boolean video : List.of(true, false)) seek.record(piece(video, 60_000, 60_000), 4000);
        seek.readyAt(5000);
        assertEquals(0, seek.goal(5050, 53_000, 300_000));
    }

    @Test void stopsSeekingWhenPlayerIgnoresRepeatedAttempts() {
        var seek = new PlaybackSeek(null);
        for (int i = 0; i < 6; i++) {
            for (boolean video : List.of(true, false)) seek.record(piece(video, i * 20_000, 20_000), i * 1000);
            seek.readyAt(3000 + i * 1000);
            assertEquals(i < 3, seek.goal(3010 + i * 1000, 0, 300_000) > 0);
        }
        seek.readyAt(16_000);
        assertEquals(0, seek.goal(16_010, 0, 300_000));
        seek.readyAt(17_000);
        assertTrue(seek.goal(17_050, 8000, 300_000) > 0);
    }

    @Test void fixedQualityRewindsOnlyAtAnIdleBoundaryAndRequiresTheActualPrefix() {
        var seek = new PlaybackSeek(null,true);
        var auto = new PlaybackSeek(null);
        for (var s : List.of(seek,auto)) {
            s.record(piece(true, 12_000, 38_000), 0);
            s.record(piece(false, 0, 50_000), 0);
            s.readyAt(13_000);
            assertEquals(0, s.goal(13_010, 13_000, 300_000));
            s.readyAt(17_000);
        }
        assertEquals(0, auto.goal(17010, 14_000, 300_000));
        assertEquals(0, seek.goal(17010, 14_000, 200_000));
        assertEquals(0, seek.goal(17020, 500, 300_000));
        assertEquals(PlaybackSeek.REWIND, seek.goal(17030, 14_000, 300_000));
        seek.readyAt(18000);
        assertEquals(0, seek.goal(18010, 15_000, 300_000));
        assertEquals(0L, seek.progress(10).get("completed"));
        seek.record(piece(true, 0, 12_000), 18100);
        seek.readyAt(18200);
        assertEquals(42_200, seek.goal(18210, 0, 300_000));
    }

    @Test void rewindAttemptsAreBoundedAndNeverIssuedWhileBusy() {
        var seek = new PlaybackSeek(null,true);
        seek.record(piece(false, 0, 30_000), 0);
        seek.record(piece(true, 10_000, 20_000), 0);
        seek.readyAt(17000);
        seek.busy();
        assertEquals(0, seek.goal(17010, 15_000, 300_000));
        for (int n = 1; n <= 5; n++) {
            seek.readyAt(16_000 + n * 6000);
            assertEquals(n <= 3 ? PlaybackSeek.REWIND : 0, seek.goal(16_000 + n * 6000 + 10, 15_000, 300_000));
        }
        assertEquals(0L, seek.progress(15).get("completed"));
    }

    private static byte[] header(int offset, int start, int length) {
        return part(20, concat(number(1,7), field(2,text("own-video")), field(13,number(1,1)),
                number(11,start), number(12,2000), number(14,length), number(17,offset)));
    }

    private PlayedFragments interrupted(Path directory) throws IOException {
        var source = new PlayedFragments("own-video", directory);
        source.accept(concat(metadata(1), segment(1,0,new byte[]{9})));
        var cut = concat(header(0,0,6), part(21,new byte[]{7,1,2}), new byte[]{21,5,7,3,4});
        assertFalse(source.acceptResponse(cut));
        assertEquals(1, source.bytes());
        assertNull(source.complete());
        return source;
    }

    private static byte[] suffix(int offset, int start, int length) {
        return concat(header(offset,start,length),part(21,new byte[]{7,5,6}),part(22,new byte[]{7}));
    }

    @Test void onlyExactContinuationWithAnEndMarkerIsPublished() throws IOException {
        var source = interrupted(root);
        assertTrue(source.acceptResponse(suffix(4,0,6)));
        assertArrayEquals(new byte[]{1,2,3,4,5,6}, Files.readAllBytes(root.resolve("part-2")));
        assertEquals(7, source.bytes());
        assertThrows(IOException.class, () -> source.acceptResponse(suffix(4,0,6)));
    }

    @Test void mismatchedResumeOrCutControlMessageCannotCompleteAnInterruptedSegment() throws IOException {
        for (byte[] invalid : List.of(suffix(3,0,6),suffix(5,0,6),suffix(4,1,6),suffix(4,0,7))) {
            var source = interrupted(Files.createTempDirectory(root,"resume"));
            assertEquals("PLAYBACK_PARTIAL_FRAGMENT", assertThrows(IOException.class,
                    () -> source.acceptResponse(invalid)).getMessage());
            assertEquals(1, source.bytes());
        }
        var source = interrupted(root);
        assertThrows(SabrWire.Rejected.class, () -> source.acceptResponse(new byte[]{44,8,1}));
        assertEquals("SABR_SERVER_REFUSED", assertThrows(SabrWire.Rejected.class,
                () -> source.acceptResponse(concat(suffix(4,0,6),part(44,new byte[0])))).getMessage());
        assertEquals("PLAYBACK_PROTECTED", assertThrows(IOException.class,
                () -> source.acceptResponse(concat(part(12,new byte[0]),suffix(4,0,6)))).getMessage());
        assertEquals(1, source.bytes());
    }

    @Test void freshFullResponseSupersedesPartialBytes() throws IOException {
        var source = interrupted(root);
        byte[] replacement = {6,5,4,3,2,1};
        assertTrue(source.acceptResponse(segment(1,1,replacement)));
        assertArrayEquals(replacement, Files.readAllBytes(root.resolve("part-2")));
        assertThrows(IOException.class, () -> source.acceptResponse(suffix(4,0,6)));
    }
}
