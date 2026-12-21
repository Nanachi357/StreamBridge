package dev.streambridge.spike;

import com.microsoft.playwright.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SabrTransferTest {
    @TempDir Path temp;
    static final int DURATION = 6000, STEP = 2000;
    static byte[] concat(byte[]... blocks) {
        var out = new ByteArrayOutputStream();
        for (var b : blocks) out.writeBytes(b);
        return out.toByteArray();
    }
    static byte[] pb(int n) {
        var buffer = new ByteArrayOutputStream();
        do {
            int low = n & 127;
            n >>>= 7;
            buffer.write(low | (n == 0 ? 0 : 128));
        } while (n != 0);
        return buffer.toByteArray();
    }
    static byte[] number(int tag, int value) { return concat(pb(tag*8), pb(value)); }
    static byte[] field(int tag, byte[] value) { return concat(pb(tag*8+2), pb(value.length), value); }
    static byte[] text(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static byte[] part(int id, byte[] value) {
        int n = value.length;
        byte[] length = n < 128 ? new byte[]{(byte)n}
                : n < 16384 ? new byte[]{(byte)(128|(n&63)),(byte)(n>>>6)}
                : new byte[]{(byte)(192|(n&31)),(byte)(n>>>5),(byte)(n>>>13)};
        return concat(new byte[]{(byte)id}, length, value);
    }
    static byte[] metadata(int quality) {
        return part(42, concat(field(1,text("own-video")),field(2,number(1,quality)),number(3,DURATION),
                number(4,3),field(5,text("video/mp4"))));
    }
    static byte[] segment(int quality, int seq, byte[] data) {
        var h = concat(number(1,7), field(2,text("own-video")), field(13,number(1,quality)),
                number(9,seq), number(8,seq==0?1:0), number(11,Math.max(0,seq-1)*STEP),
                number(12,seq==0?0:STEP), number(14,data.length));
        return concat(part(20,h),part(21,concat(new byte[]{7},data)),part(22,new byte[]{7}));
    }

    @Test void wireRejectsTruncationUnmatchedHeadersProtectionAndChangedFormat() {
        byte[] valid=concat(metadata(1),segment(1,1,new byte[]{1,2,3}));
        var parsed=SabrWire.read(valid,null);
        assertEquals(1,parsed.segments().size());
        assertThrows(SabrWire.Rejected.class,()->SabrWire.read(Arrays.copyOf(valid,valid.length-1),null));
        assertThrows(SabrWire.Rejected.class,()->SabrWire.read(metadata(2),parsed.format()));
        assertThrows(SabrWire.Rejected.class,()->SabrWire.read(concat(valid,part(21,new byte[]{8})),null));
        for (int partId : List.of(44,54))
            assertEquals("SABR_SERVER_REFUSED",assertThrows(SabrWire.Rejected.class,
                    ()->SabrWire.read(concat(valid,part(partId,new byte[0])),null)).getMessage());
        assertArrayEquals(new byte[]{32,(byte)0xd0,15,(byte)0x8a,1,2,8,2},SabrWire.request(2,STEP));
    }

    @Test void protectedSamplesAndUnboundedBoxesAreRejectedBeforeRemuxing() {
        byte[] encrypted = ByteBuffer.allocate(24).putInt(24).put(text("stsd")).putInt(0)
                .putInt(1).putInt(8).put(text("encv")).array();
        byte[] moov = ByteBuffer.allocate(8+encrypted.length).putInt(8+encrypted.length)
                .put(text("moov")).put(encrypted).array();
        assertEquals("SABR_PROTECTED_MEDIA", assertThrows(SabrWire.Rejected.class,
                () -> SabrMp4.check(moov,true)).getMessage());
        assertThrows(SabrWire.Rejected.class, () -> SabrMp4.check(new byte[8],false));
    }

    private static byte[] policy() {
        return part(47,concat(field(1,number(2,250)),field(2,number(1,8192)),
                field(3,text("own-video")),number(4,1000),number(5,500)));
    }

    @Test void bufferingPolicyIsScopedToItsVideoAndRefusalWinsOverUnsupportedControls() {
        assertEquals(2,SabrWire.read(concat(policy(),metadata(2)),null).format().itag());
        assertThrows(SabrWire.Rejected.class,()->SabrWire.read(concat(part(47,field(3,text("other"))),metadata(2)),null));
        for (int status : List.of(2,3)) {
            var message=part(58,number(1,status));
            var failure=assertThrows(SabrWire.Rejected.class,()->SabrWire.read(concat(policy(),message),null));
            assertEquals(status==3?"SABR_SERVER_REFUSED":"SABR_PROTECTION_STATUS_UNSUPPORTED",failure.getMessage());
        }
        var mixed=concat(policy(),part(52,new byte[0]),part(58,number(1,3)));
        assertEquals("SABR_SERVER_REFUSED",assertThrows(SabrWire.Rejected.class,()->SabrWire.read(mixed,null)).getMessage());
    }

    @Test void earlyRefusalSurvivesLateResponsesUntilNavigation() {
        var catalog = new HlsCandidateCatalog(s -> "fixture");
        String url = "https://fixture.example/refused";
        assertThrows(SabrWire.Rejected.class, () -> catalog.observeSabr(url, "", "", part(44, new byte[0])));
        assertTrue(catalog.versionedSnapshot().serverRefusalObserved());
        long revision = catalog.revision();
        assertEquals("SABR_SERVER_REFUSED", assertThrows(SabrWire.Rejected.class,
                () -> catalog.observeSabr(url, "", "", policy())).getMessage());
        assertEquals(revision, catalog.revision());
        assertTrue(catalog.snapshot().isEmpty());
        catalog.clear();
        assertFalse(catalog.versionedSnapshot().serverRefusalObserved());
    }
}
