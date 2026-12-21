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
