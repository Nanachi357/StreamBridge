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
