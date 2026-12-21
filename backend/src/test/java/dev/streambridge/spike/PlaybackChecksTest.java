package dev.streambridge.spike;

import java.io.IOException;
import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PlaybackChecksTest {
    @TempDir Path root;
    private static String row(int stream, String hex) {
        return stream + ", 0, 0, 1, 123, " + hex.repeat(64) + "\n";
    }

    @Test void matchesPerTrackAcrossGroupBoundariesEvenWhenOutputInterleavesPackets() throws Exception {
        Path first = Files.writeString(root.resolve("first"), "#hash: SHA256\n" + row(0,"a"));
        Path second = Files.writeString(root.resolve("second"), row(0,"b"));
        Path audio = Files.writeString(root.resolve("audio"), row(0,"c"));
        Path output = Files.writeString(root.resolve("final"), row(0,"a") + row(1,"c") + row(0,"b"));
        assertEquals(2, PlaybackChecks.compare(output, 0, List.of(first,second)));
        assertEquals(1, PlaybackChecks.compare(output, 1, List.of(audio)));
        for (var bad : List.of(List.of(second,first), List.of(first), List.of(first,second,second), List.of(first,audio))) {
            assertEquals("PLAYBACK_PACKET_MISMATCH", assertThrows(IOException.class,
                    () -> PlaybackChecks.compare(output, 0, bad)).getMessage());
        }
        Files.writeString(second, "# no media\n");
        assertEquals("PLAYBACK_EMPTY_TRACK", assertThrows(IOException.class,
                () -> PlaybackChecks.compare(output, 0, List.of(first,second))).getMessage());
    }

    @Test void webmExcerptPreservesSizeFieldWidthAndRejectsBrokenHeaders() throws IOException {
        byte[] header = {0x18,0x53,(byte)0x80,0x67,0x40,1,42};
        PlaybackChecks.excerptHeader(header);
        assertArrayEquals(new byte[]{0x18,0x53,(byte)0x80,0x67,0x7f,-1,42},header);
        assertThrows(IOException.class, () -> PlaybackChecks.excerptHeader(new byte[5]));
        header[4] = 0;
        assertThrows(IOException.class, () -> PlaybackChecks.excerptHeader(header));
        header[4] = 1;
        assertThrows(IOException.class, () -> PlaybackChecks.excerptHeader(header));
    }
}
