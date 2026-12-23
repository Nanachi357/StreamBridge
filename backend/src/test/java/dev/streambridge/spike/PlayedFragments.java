package dev.streambridge.spike;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;

/** Collect only complete, clear segments for one explicitly chosen asset. No network client. */
final class PlayedFragments {
    static final int MAX_RESPONSE = 16 * 1024 * 1024;
    // Adaptive renditions of one asset can end on different frame boundaries (e.g. 30 vs 60 fps).
    // Each join still requires adjacent timestamps within 1 ms, and the final rendition must reach its own end.
    static final long TRACK_END_TOLERANCE_MS = 300;
    private static final long MAX_MEDIA = 4L * 1024 * 1024 * 1024;
    record Format(String identity, String mime, long end) {
        boolean video() { return mime.startsWith("video/"); }
    }
    record Part(Format format, long start, long duration, Path path) {}
    record Track(List<Part> parts, long end) {}
    record Pair(Track video, Track audio) {}
    private record Receiving(SabrWire.Fields header, Format format, ByteArrayOutputStream bytes) {}
    private record Slice(Format format, long start, long duration, int length) {
        static Slice of(Format format, SabrWire.Fields h) {
            return new Slice(format, h.value(11), h.value(12), h.integer(14));
        }
    }

    private final Map<Slice, byte[]> prefixes = new HashMap<>();
    interface Listener { void received(Part part, Path init); }
    private final Listener onPart;
    private final Set<Format> excluded = new HashSet<>();
    private final int height;
    private boolean targetSeen, videoBeginning;
    int height() { return height; }
    boolean targetSeen() { return targetSeen; }
    boolean videoBeginning() { return videoBeginning; }
    private final String asset;
    private final Path directory;
    private final Map<String, Format> formats = new HashMap<>();
    private final Map<Format,Path> init = new HashMap<>();
    private final Map<Format,NavigableMap<Long,Part>> tracks = new LinkedHashMap<>();
    private long stored;
    private int files;
    private boolean videoTail, audioTail;

    PlayedFragments(String asset, Path directory) {
        this(asset, directory, (part, init) -> {});
    }

    PlayedFragments(String asset, Path directory, Listener onPart) {
        this(asset, directory, onPart, 0);
    }

    PlayedFragments(String asset, Path directory, Listener onPart, int height) {
        this.height = height;
        this.onPart = onPart;
        if (!asset.matches("[a-zA-Z0-9_-]{1,128}")) throw new IllegalArgumentException("INVALID_SOURCE_ID");
        this.asset = asset;
        this.directory = directory;
    }
    private static IOException fail(String code) { return new IOException(code); }
    private static String identity(SabrWire.Fields fields,int key) {
        var bytes = fields.blobs().get(key);
        if (bytes == null || bytes.remaining()>1024) throw new SabrWire.Rejected("PLAYBACK_INVALID_FORMAT");
        var id = new SabrWire.Fields(bytes.duplicate());
        return id.integer(1) + ":" + id.value(2) + ":" + (id.blobs().containsKey(3) ? id.text(3) : "");
    }
    void accept(byte[] reply) throws IOException {
        if (reply.length>MAX_RESPONSE) throw fail("PLAYBACK_RESPONSE_LIMIT");
        parse(reply, null);
    }

    // Chrome may cancel an in-flight body at a seek. Only a media payload may be
    // split. Never reinterpret a cut control message or a refusal as media.
    boolean acceptResponse(byte[] reply) throws IOException {
        if (reply.length > MAX_RESPONSE) throw fail("PLAYBACK_RESPONSE_LIMIT");
        var wire = ByteBuffer.wrap(reply);
        for (int count = 0; wire.hasRemaining(); count++) {
            if (count >= 4096) throw fail("PLAYBACK_RESPONSE_LIMIT");
            int start = wire.position();
            int type = SabrWire.umpInt(wire);
            int length = SabrWire.umpInt(wire);
            if (type == 21 && length > wire.remaining() && length <= MAX_RESPONSE) {
                parse(Arrays.copyOf(reply, start), wire.slice());
                return false;
            }
            SabrWire.take(wire, length);
        }
        return parse(reply, ByteBuffer.allocate(0));
    }

    private boolean parse(byte[] reply, ByteBuffer tail) throws IOException {
        SabrWire.checkForRefusal(reply);
        var wire=ByteBuffer.wrap(reply);
        var receiving=new HashMap<Integer,Receiving>();
        while (wire.hasRemaining()) {
            int type=SabrWire.umpInt(wire);
            var part=SabrWire.take(wire,SabrWire.umpInt(wire));
            if (type==12) throw fail("PLAYBACK_PROTECTED");
            if (type==42) {
                var f=new SabrWire.Fields(part);
                if (!asset.equals(f.text(1))) continue;
                String mime=f.text(5).toLowerCase(Locale.ROOT);
                String container = mime.split(";", 2)[0].strip();
                if (!Set.of("video/mp4", "audio/webm", "audio/mp4", "video/webm").contains(container)) continue;
                String id=identity(f,2);
                long end=f.value(3);
                if (end<=0 || end>86_400_000 || formats.size()>=128 && !formats.containsKey(id)) throw fail("PLAYBACK_FORMAT_LIMIT");
                var format=new Format(id,mime,end);
                var previous=formats.putIfAbsent(id,format);
                if (previous!=null && !previous.equals(format)) throw fail("PLAYBACK_FORMAT_CHANGED");
            } else if (type==20) {
                var h=new SabrWire.Fields(part);
                int id=h.integer(1);
                if (receiving.containsKey(id)) throw fail("PLAYBACK_INCOMPLETE_FRAGMENT");
                if (!asset.equals(h.text(2))) continue;
                var format=formats.get(identity(h,13));
                if (format==null || excluded.contains(format)) continue;
                if (id>255 || h.value(7)>0 || h.value(18)>=0) throw fail("PLAYBACK_PARTIAL_FRAGMENT");
                int length=h.integer(14);
                if(length<1 || length>MAX_RESPONSE) throw fail("PLAYBACK_FRAGMENT_LIMIT");
                var bytes = new ByteArrayOutputStream();
                byte[] prefix = prefixes.remove(Slice.of(format, h));
                long offset = h.value(17);
                if (offset > 0) {
                    if (h.value(8) == 1 || prefix == null || offset != prefix.length || offset >= length)
                        throw fail("PLAYBACK_PARTIAL_FRAGMENT");
                    bytes.writeBytes(prefix);
                }
                receiving.put(id, new Receiving(h, format, bytes));
            } else if (type==21 || type==22) {
                if (!part.hasRemaining()) throw fail("PLAYBACK_INVALID_FRAGMENT");
                int id=part.get()&255;
                var r=receiving.get(id);
                if (r==null) continue;
                int length=r.header.integer(14);
                if(type==21) {
                    if (r.bytes.size()+part.remaining()>length) throw fail("PLAYBACK_INVALID_FRAGMENT");
                    r.bytes.write(part.array(),part.arrayOffset()+part.position(),part.remaining());
                } else {
                    if (part.hasRemaining() || r.bytes.size()!=length) throw fail("PLAYBACK_INCOMPLETE_FRAGMENT");
                    save(r); receiving.remove(id);
                }
            }
        }
        if (receiving.isEmpty()) return true;
        if (tail == null) throw fail("PLAYBACK_INCOMPLETE_FRAGMENT");
        if (tail.hasRemaining()) {
            var pending = receiving.get(tail.get() & 255);
            if (pending != null) {
                if (pending.bytes.size() + tail.remaining() > pending.header.integer(14))
                    throw fail("PLAYBACK_INVALID_FRAGMENT");
                pending.bytes.write(tail.array(), tail.arrayOffset() + tail.position(), tail.remaining());
            }
        }
        int buffered = prefixes.values().stream().mapToInt(p -> p.length).sum();
        for (var pending : receiving.values()) {
            int size = pending.bytes.size();
            if (size == 0) continue;
            Slice key = Slice.of(pending.format, pending.header);
            buffered += size;
            if (pending.header.value(8) == 1 || size > key.length || prefixes.size() >= 4 ||
                    buffered > MAX_RESPONSE || prefixes.putIfAbsent(key, pending.bytes.toByteArray()) != null)
                throw fail("PLAYBACK_INCOMPLETE_FRAGMENT");
        }
        return false;
    }
    private void save(Receiving r) throws IOException {
        var h=r.header;
        boolean isInit=h.value(8)==1;
        if (height != 0 && r.format.video()) {
            if (isInit) {
                if (!r.format.mime.startsWith("video/mp4") || SabrMp4.videoHeight(r.bytes.toByteArray()) != height) {
                    if (init.containsKey(r.format)) throw fail("PLAYBACK_FORMAT_CHANGED");
                    excluded.add(r.format);
                    return;
                }
            } else if (!init.containsKey(r.format)) {
                // Never admit unclassified media to the seek timeline.
                return;
            }
        }
        var track=tracks.computeIfAbsent(r.format,unused->new TreeMap<>());
        long start=h.value(11), duration=h.value(12);
        if (!isInit && (start<0 || duration<=0 || start>r.format.end || duration>r.format.end-start+3))
            throw fail("PLAYBACK_INVALID_TIMELINE");
        Path existing=isInit?init.get(r.format):track.containsKey(start)?track.get(start).path:null;
        if(existing!=null) {
            if (!isInit && duration != track.get(start).duration) throw fail("PLAYBACK_CONFLICTING_FRAGMENT");
            if(Files.size(existing)!=r.bytes.size() || !Arrays.equals(Files.readAllBytes(existing),r.bytes.toByteArray())) throw fail("PLAYBACK_CONFLICTING_FRAGMENT");
            return;
        }
        if (stored+r.bytes.size()>MAX_MEDIA || files>=30000) throw fail("PLAYBACK_STORAGE_LIMIT");
        Path file=directory.resolve("part-"+(++files));
        try(var out=Files.newOutputStream(file,StandardOpenOption.CREATE_NEW)) { r.bytes.writeTo(out); }
        stored+=r.bytes.size();
        if (isInit) init.put(r.format,file);
        else {
            var part = new Part(r.format, start, duration, file);
            track.put(start, part);
            if (r.format.video()) {
                targetSeen = true;
                if (start <= 1) videoBeginning = true;
            }
            if (init.containsKey(r.format)) onPart.received(part, init.get(r.format));
            if (Math.abs(start + duration - r.format.end) <= 3) {
                if (r.format.video()) videoTail = true;
                else audioTail = true;
            }
        }
    }
    Path initialization(Format format) { return init.get(format); }
    long bytes() { return stored; }

    // Work backwards so an incomplete preferred rendition cannot obscure a complete alternative.
    // Audio stays in one rendition. A video switch must preserve codec, asset duration and continuity.
    private Track track(boolean video) {
        var parts = new ArrayList<Part>();
        for (var entry : tracks.entrySet()) {
            if (entry.getKey().video() == video && init.containsKey(entry.getKey())) {
                parts.addAll(entry.getValue().values());
            }
        }
        parts.sort(Comparator.comparingLong(Part::start).reversed());
        var reachable = new HashMap<Long, List<Part>>();
        var successor = new HashMap<Part, Part>();
        for (var part : parts) {
            long end = part.start + part.duration;
            if (Math.abs(end - part.format.end) > 3) {
                Part next = null;
                for (long offset : new long[]{0, -1, 1}) {
                    for (var option : reachable.getOrDefault(end + offset, List.of())) {
                        if (option.start <= part.start || option.start + option.duration <= end) continue;
                        if (option.format.equals(part.format)) {
                            next = option;
                            break;
                        }
                        if (next == null && video && compatible(part.format, option.format)) next = option;
                    }
                    if (next != null && next.format.equals(part.format)) break;
                }
                if (next == null) continue;
                successor.put(part, next);
            }
            reachable.computeIfAbsent(part.start, ignored -> new ArrayList<>()).add(part);
        }
        var starts = reachable.getOrDefault(0L, reachable.getOrDefault(1L, List.of()));
        if (starts.isEmpty()) return null;
        var chain = new ArrayList<Part>();
        for (var part = starts.getFirst(); part != null; part = successor.get(part)) chain.add(part);
        var last = chain.getLast();
        return new Track(List.copyOf(chain), last.start + last.duration);
    }

    private static boolean compatible(Format first, Format second) {
        String codec = family(first.mime);
        return !codec.isEmpty() && codec.equals(family(second.mime)) && Math.abs(first.end - second.end) <= TRACK_END_TOLERANCE_MS;
    }

    static String family(String mime) {
        for (String field : mime.split(";")) {
            String value = field.strip();
            if (value.startsWith("codecs=")) {
                return value.substring(7).strip().replace("\"", "").split("[.,]", 2)[0];
            }
        }
        return "";
    }
    Pair complete() {
        if (!videoTail || !audioTail) return null;
        var v=track(true);
        if(v==null)return null;
        var a=track(false);
        return a!=null && Math.abs(v.end-a.end)<=TRACK_END_TOLERANCE_MS ? new Pair(v,a) : null;
    }
}
