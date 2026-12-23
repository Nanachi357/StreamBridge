package dev.streambridge.spike;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** Validate clear AVC/AAC fragments and read native playback video descriptions. Never give protected sample entries to FFmpeg. */
final class SabrMp4 {
    private static final Set<String> CONTAINERS = Set.of("moov", "trak", "mdia", "minf", "stbl", "moof", "traf");
    private static final Set<String> PROTECTION = Set.of("pssh", "sinf", "senc", "saiz", "saio", "uuid");

    private static final class Scan {
        final Set<String> seen = new HashSet<>();
        final boolean videoOnly;
        int budget = 4096;
        int height;

        Scan(byte[] bytes, boolean videoOnly) {
            this.videoOnly = videoOnly;
            scan(ByteBuffer.wrap(bytes), 0, this);
        }
    }

    static int videoHeight(byte[] init) {
        var result = new Scan(init, true);
        if (!result.seen.containsAll(Set.of("ftyp", "moov")) || result.seen.contains("moof") ||
                result.height == 0) throw invalid();
        return result.height;
    }

    static void check(byte[] bytes, boolean init) {
        var seen = new Scan(bytes, false).seen;
        var required = init ? Set.of("ftyp", "moov", "avc", "mp4a") : Set.of("moof", "mdat");
        if (!seen.containsAll(required) || seen.contains(init ? "moof" : "moov")) throw invalid();
    }

    private static void scan(ByteBuffer boxes, int depth, Scan state) {
        if (depth > 8) throw invalid();
        while (boxes.hasRemaining()) {
            if (boxes.remaining() < 8 || --state.budget < 0) throw invalid();
            long size = Integer.toUnsignedLong(boxes.getInt());
            String type = type(boxes);
            // The transport budget fits inside a 32-bit box. Open-ended and extended boxes are unsupported.
            if (size < 8 || size - 8 > boxes.remaining()) throw invalid();
            int length = (int)size - 8;
            ByteBuffer content = boxes.slice(boxes.position(), length);
            boxes.position(boxes.position() + length);
            if (PROTECTION.contains(type)) throw new SabrWire.Rejected("SABR_PROTECTED_MEDIA");
            if (type.equals("sgpd") || type.equals("sbgp")) {
                if (length < 8) throw invalid();
                content.position(4);
                if (type(content).equals("seig")) throw new SabrWire.Rejected("SABR_PROTECTED_MEDIA");
            }
            if (depth == 0) {
                switch (type) {
                    case "ftyp", "moov", "moof", "mdat" -> { if (!state.seen.add(type)) throw invalid(); }
                    case "free", "styp", "sidx" -> { }
                    default -> throw invalid();
                }
            }
            if (type.equals("stsd")) {
                if (state.videoOnly && depth != 5) throw invalid();
                sampleDescription(content, state);
            }
            if (CONTAINERS.contains(type)) scan(content, depth + 1, state);
        }
    }

    private static void sampleDescription(ByteBuffer content, Scan state) {
        if (content.remaining() < 16 || content.getInt() != 0 || content.getInt() != 1) throw invalid();
        long size = Integer.toUnsignedLong(content.getInt());
        if (size != content.remaining() + 4L) throw invalid();
        String sample = type(content);
        if (sample.equals("encv") || sample.equals("enca")) throw new SabrWire.Rejected("SABR_PROTECTED_MEDIA");
        if (state.videoOnly) {
            // ISO BMFF VisualSampleEntry, relative to the end of the box header.
            if (state.height != 0 || !Set.of("av01", "vp09", "avc1", "avc3", "hvc1", "hev1").contains(sample)
                    || content.remaining() < 78 || content.getShort(content.position() + 24) == 0) throw invalid();
            state.height = Short.toUnsignedInt(content.getShort(content.position() + 26));
            return;
        }
        if (sample.equals("avc1") || sample.equals("avc3")) sample = "avc";
        if (!(sample.equals("avc") || sample.equals("mp4a")) || !state.seen.add(sample)) throw invalid();
    }

    private static String type(ByteBuffer buffer) {
        byte[] name = new byte[4];
        buffer.get(name);
        return new String(name, StandardCharsets.ISO_8859_1);
    }
    private static SabrWire.Rejected invalid() { return new SabrWire.Rejected("SABR_UNSUPPORTED_RESPONSE"); }
}
