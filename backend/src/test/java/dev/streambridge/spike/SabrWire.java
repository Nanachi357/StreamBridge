package dev.streambridge.spike;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Clear finite MP4 subset of SABR. UMP lengths and protobuf integers use different encodings. */
final class SabrWire {
    record Format(String asset, int itag, int segments, long durationMs) {
        Format {
            if (asset.isBlank() || asset.length() > 256 || itag <= 0 || segments < 1 || segments > 10000
                    || durationMs < 1 || durationMs > 86_400_000) throw invalid();
        }
        @Override public String toString() { return "SABR format " + itag; }
    }
    record Segment(int sequence, boolean init, long start, long duration, byte[] bytes) {}
    record Reply(Format format, List<Segment> segments) {}
    private SabrWire() {}
    static boolean isContentType(String value) {
        return value != null && value.split(";", 2)[0].strip().equalsIgnoreCase("application/vnd.yt-ump");
    }

    static byte[] request(int itag, long startMs) {
        var id = new ByteArrayOutputStream();
        number(id, 1, itag);
        var req = new ByteArrayOutputStream();
        number(req, 4, startMs);
        varint(req, (17 << 3) | 2); // selected_video_format_ids
        varint(req, id.size());
        req.writeBytes(id.toByteArray());
        return req.toByteArray();
    }
    private static void number(ByteArrayOutputStream out, int field, long value) {
        varint(out, field << 3);
        varint(out, value);
    }
    private static void varint(ByteArrayOutputStream out, long n) {
        while (n >= 128) {
            out.write((int) n | 128);
            n >>>= 7;
        }
        out.write((int)n);
    }
    static final class Rejected extends IllegalArgumentException {
        Rejected(String code) { super(code); }
    }
    private static Rejected invalid() { return new Rejected("SABR_UNSUPPORTED_RESPONSE"); }

    private static int next(ByteBuffer b) {
        if (!b.hasRemaining()) throw invalid();
        return b.get() & 255;
    }
    static int umpInt(ByteBuffer b) {
        int first = next(b);
        if (first < 128) return first;
        int extra = first < 192 ? 1 : first < 224 ? 2 : first < 240 ? 3 : 4;
        int bits = extra == 4 ? 0 : 7 - extra;
        long value = first & ((1 << bits) - 1);
        for (int i = 0; i < extra; i++) value |= (long) next(b) << (bits + 8 * i);
        if (value > Integer.MAX_VALUE) throw invalid();
        return (int)value;
    }
    private static long protobufInt(ByteBuffer b) {
        long n = 0;
        for (int shift = 0; shift <= 56; shift += 7) {
            int part = next(b);
            n |= (long)(part & 127) << shift;
            if (part < 128) return n;
        }
        throw invalid();
    }
    static ByteBuffer take(ByteBuffer b, long n) {
        if (n < 0 || n > b.remaining()) throw invalid();
        var part = b.slice(b.position(), (int)n);
        b.position(b.position() + (int)n);
        return part;
    }

    record Fields(Map<Integer, Long> numbers, Map<Integer, ByteBuffer> blobs) {
        Fields(ByteBuffer b) {
            this(new HashMap<>(), new HashMap<>());
            while (b.hasRemaining()) {
                long tag = protobufInt(b);
                if (tag < 8 || tag > Integer.MAX_VALUE) throw invalid();
                int id = (int)(tag >>> 3);
                if (numbers.containsKey(id) || blobs.containsKey(id) || numbers.size()+blobs.size() >= 64) throw invalid();
                switch ((int)tag & 7) {
                    case 0 -> numbers.put(id, protobufInt(b));
                    case 2 -> blobs.put(id, take(b, protobufInt(b)));
                    default -> throw invalid();
                }
            }
        }
        long value(int key) { return numbers.getOrDefault(key, -1L); }
        int integer(int key) {
            long n = value(key);
            if (n < 0 || n > Integer.MAX_VALUE) throw invalid();
            return (int)n;
        }
        String text(int key) {
            var b = blobs.get(key);
            if (b == null || b.remaining() > 512) throw invalid();
            try { return StandardCharsets.UTF_8.newDecoder().decode(b.duplicate()).toString(); }
            catch (java.nio.charset.CharacterCodingException invalidText) { throw invalid(); }
        }
        int formatId(int key) {
            var b = blobs.get(key);
            if (b == null) throw invalid();
            var fields = new Fields(b.duplicate());
            if (fields.numbers.size()!=1 || !fields.blobs.isEmpty()) throw invalid();
            return fields.integer(1);
        }
    }

    // Framing is independent of the media profile. A later refusal must still win
    // when an earlier part describes a control or media format we cannot consume.
    static void checkForRefusal(byte[] body) {
        ByteBuffer wire = ByteBuffer.wrap(body);
        int parts = 0;
        while (wire.hasRemaining()) {
            if (++parts > 4096) throw invalid();
            int type = umpInt(wire);
            ByteBuffer part = take(wire, umpInt(wire));
            if (type == 44 || type == 54) throw new Rejected("SABR_SERVER_REFUSED");
            if (type == 58 && new Fields(part).value(1) == 3)
                throw new Rejected("SABR_SERVER_REFUSED");
        }
    }

    private static void validateThresholds(Fields fields, Set<Integer> allowed) {
        if (!allowed.containsAll(fields.numbers.keySet())) throw invalid();
        for (int key : fields.numbers.keySet()) fields.integer(key);
    }

    // Buffering and timeouts in this message are player hints. The offline transfer
    // keeps its own deadlines and still validates the format, sequence and tracks.
    private static String startPolicy(ByteBuffer part) {
        Fields policy = new Fields(part);
        validateThresholds(policy, Set.of(4, 5));
        for (var entry : policy.blobs.entrySet()) {
            if (entry.getKey() == 3) continue;
            if (entry.getKey() != 1 && entry.getKey() != 2) throw invalid();
            Fields thresholds = new Fields(entry.getValue());
            validateThresholds(thresholds, Set.of(1, 2));
            if (!thresholds.blobs.isEmpty()) throw invalid();
        }
        return policy.blobs.containsKey(3) ? policy.text(3) : null;
    }

    static Reply read(byte[] body, Format expected) {
        checkForRefusal(body);
        String policyAsset = null;
        var wire = ByteBuffer.wrap(body);
        Format format = expected;
        var segments = new ArrayList<Segment>();
        Fields header = null;
        ByteArrayOutputStream media = null;
        int parts = 0;
        while (wire.hasRemaining()) {
            if (++parts > 4096) throw invalid();
            int type = umpInt(wire);
            ByteBuffer part = take(wire, umpInt(wire));
            switch (type) {
                case 47 -> {
                    String asset = startPolicy(part);
                    if (asset != null) {
                        if (policyAsset != null && !asset.equals(policyAsset)) throw invalid();
                        policyAsset = asset;
                    }
                }
                case 42 -> { // FormatInitializationMetadata
                    var fields = new Fields(part);
                    if (!fields.text(5).split(";",2)[0].strip().equalsIgnoreCase("video/mp4")) throw invalid();
                    var observed = new Format(fields.text(1), fields.formatId(2), fields.integer(4), fields.value(3));
                    if (format != null && !format.equals(observed)) throw invalid();
                    format = observed;
                }
                case 20 -> {
                    if (header != null) throw invalid();
                    if (format == null) throw new Rejected("SABR_METADATA_PENDING");
                    header = new Fields(part);
                    if (header.integer(1)>255 || header.integer(14)==0 || header.integer(14)>body.length
                            || !header.text(2).equals(format.asset) || header.formatId(13)!=format.itag
                            || (header.value(3) >= 0 && header.value(3) != format.itag())
                            || header.value(4) >= 0 || header.blobs().containsKey(5)
                            || header.value(8)>1 || header.value(7)>0 || header.value(17)>0 || header.value(18)>=0) throw invalid();
                    media = new ByteArrayOutputStream();
                }
                case 21 -> {
                    if (header == null || next(part)!=header.integer(1)
                            || part.remaining()>header.integer(14)-media.size()) throw invalid();
                    media.write(body,part.arrayOffset()+part.position(),part.remaining());
                }
                case 22 -> {
                    if (header == null || next(part)!=header.integer(1) || part.hasRemaining()
                            || media.size()!=header.integer(14)) throw invalid();
                    segments.add(new Segment(header.integer(9),header.value(8)==1,header.value(11),
                            header.value(12),media.toByteArray()));
                    media = null;
                    header = null;
                }
                case 12 -> throw new Rejected("SABR_PROTECTED_MEDIA");
                case 58 -> throw new Rejected("SABR_PROTECTION_STATUS_UNSUPPORTED");
                default -> throw invalid(); // Including redirects, encryption and session challenges.
            }
        }
        if (header != null) throw invalid();
        if (format == null) throw new Rejected("SABR_METADATA_PENDING");
        if (policyAsset != null && !format.asset().equals(policyAsset)) throw invalid();
        return new Reply(format,List.copyOf(segments));
    }
}
