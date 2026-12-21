package dev.streambridge.spike;

import java.net.URI;
import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;

/** Single-thread-owned observation catalog with revision-checked choices. Never fetches media. */
final class HlsCandidateCatalog {
    static final int RETAINED_MANIFESTS = 100;
    // Keep room for the protocol envelope below LocalUiSession's 256 KiB line bound.
    static final int SNAPSHOT_CHARACTERS = 192 * 1024;
    enum AudioSource { UNKNOWN, IN_BAND_DECLARED, SEPARATE_PLAYLIST }
    // Observation only: valid playlist metadata is not proof of access, codecs or download success.
    enum PlaylistStatus { NOT_OBSERVED, NOT_REQUIRED, VOD_METADATA_VALID, UNSUPPORTED_OR_INVALID }
    record AudioView(String id, String language, String name, AudioSource source, boolean playlistObserved,
                     PlaylistStatus playlistStatus) {
        @Override public String toString() {
            return "AudioView[id=" + id + ", language=" + language + ", source=" + source
                    + ", playlistObserved=" + playlistObserved + ", name omitted]";
        }
    }
    record PlayerView(String id, String resource) { }
    // An empty audio list means UNKNOWN, never a claim that the variant has no audio.
    record VariantView(String id, String resolution, long bandwidth, boolean playlistObserved,
                       List<AudioView> audio, BigDecimal durationSeconds, PlaylistStatus playlistStatus) {
        VariantView { audio = List.copyOf(audio); }
    }
    record CandidateView(String id, String resource, ObservedHlsManifest.Kind kind, List<String> frames,
                         List<VariantView> variants, int segmentCount, boolean keyTagObserved, boolean metadataUsable,
                         boolean serverRefused, List<PlayerView> players, BigDecimal durationSeconds, long selectionRevision) {
        CandidateView { frames = List.copyOf(frames); variants = List.copyOf(variants); players = List.copyOf(players); }
    }
    record Snapshot(long revision, List<CandidateView> candidates, long evictedManifests,
                    String pinnedCandidateId, String pinNotice, boolean serverRefusalObserved) {
        Snapshot { candidates = List.copyOf(candidates); }
    }
    record Choice(long revision, String candidateId, String variantId, String audioId,
                  URI master, URI media, URI separateAudio, AudioSource audioSource, String resolution) {
        @Override public String toString() {
            return "Choice[revision=" + revision + ", " + candidateId + "/" + variantId + "/" + audioId
                    + ", resolution=" + resolution + ", audio=" + audioSource + ", URLs omitted]";
        }
    }

    private static final class Entry {
        final String id;
        final Set<String> frames = new LinkedHashSet<>();
        final Set<PlayerView> players = new LinkedHashSet<>();
        ObservedHlsManifest manifest;
        SabrWire.Format sabr;
        String mediaBody;
        boolean keyEverObserved;
        boolean observedAsChild;
        boolean lastParseValid = true;
        PlaylistStatus playlistStatus = PlaylistStatus.NOT_OBSERVED;
        long lastSeen;
        long selectionRevision;
        SelectionState selectionState;
        Entry(String id) { this.id = id; }
    }
    // A standalone selection identifies the observed segment list as well as its URL.
    private record SelectionState(ObservedHlsManifest manifest, boolean usable, boolean protectedMedia, String standaloneBody, SabrWire.Format sabr) { }
    // Identity is the exact observed URL, NOT its short display hash. URLs never leave via a view.
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final LinkedHashSet<String> refusedSabrUrls = new LinkedHashSet<>();
    private final Function<String, String> redact;
    private long revision;
    private long nextId, observationSequence, evictedManifests;
    private long nextSelectionRevision;
    private String pinnedCandidateId = "", pinNotice = "";

    HlsCandidateCatalog(Function<String, String> redact) { this.redact = Objects.requireNonNull(redact); }

    String observe(String url, String frameUrl, String body) {
        return observe(url, frameUrl, "", body);
    }

    String observe(String url, String frameUrl, String frameId, String body) {
        checkRefused(url);
        if (entries.containsKey(url) && entries.get(url).sabr != null) {
            rejectSabr(url);
            throw new IllegalArgumentException("Source protocol changed");
        }
        ObservedHlsManifest parsed;
        try {
            parsed = ObservedHlsManifest.parse(URI.create(url), body);
        } catch (IllegalArgumentException failure) {
            Entry previous = entries.get(url);
            if (previous != null && previous.lastParseValid) {
                previous.lastParseValid = false;
                previous.playlistStatus = PlaylistStatus.UNSUPPORTED_OR_INVALID;
                revision++;
            }
            throw new IllegalArgumentException("Invalid or unsupported HLS metadata");
        }
        String frame = redact.apply(frameUrl);
        var player = new PlayerView(frameId, frame);
        Entry entry = entries.get(url);
        if (entry == null) {
            if (entries.size() >= RETAINED_MANIFESTS) {
                evictOldest();
            }
            entry = new Entry("C" + (++nextId));
            entries.put(url, entry);
        }
        entry.lastSeen = ++observationSequence;
        String mediaBody = parsed.kind() == ObservedHlsManifest.Kind.MEDIA ? body : null;
        boolean changed = !parsed.equals(entry.manifest) || !Objects.equals(mediaBody, entry.mediaBody) || !entry.lastParseValid
                || (entry.frames.size() < 8 && !entry.frames.contains(frame))
                || (entry.players.size() < 8 && !entry.players.contains(player));
        // Validate once per changed body, not for every catalog snapshot. No requests are made.
        if (!Objects.equals(mediaBody, entry.mediaBody) || !entry.lastParseValid) {
            entry.playlistStatus = playlistStatus(URI.create(url), mediaBody);
        }
        entry.manifest = parsed; // Retain old metadata on failure, but mark it unusable for choices.
        entry.mediaBody = mediaBody;
        entry.lastParseValid = true;
        entry.keyEverObserved |= parsed.keyTagObserved();
        if (entry.frames.size() < 8) entry.frames.add(frame);
        if (entry.players.size() < 8) entry.players.add(player);
        preserveKeyEvidence();
        if (changed) {
            revision++;
            for (String childUrl : childPlaylists()) {
                Entry child = entries.get(childUrl);
                if (child != null && child.manifest.kind() == ObservedHlsManifest.Kind.MEDIA) {
                    child.observedAsChild = true;
                    if (child.id.equals(pinnedCandidateId)) pinnedCandidateId = "";
                }
            }
            // Bound the retained UI representation as well as the number of raw manifests.
            while (!entries.isEmpty() && UiProtocol.json(versionedSnapshot()).length() > SNAPSHOT_CHARACTERS) evictOldest();
        }
        return entry.id;
    }

    String observeSabr(String url, String frame, String playerId, byte[] bytes) {
        checkRefused(url);
        Entry entry = entries.get(url);
        SabrWire.Format format;
        try {
            if (entry != null && (entry.sabr == null || !entry.lastParseValid)) {
                SabrWire.checkForRefusal(bytes);
                throw new IllegalArgumentException("SOURCE_CHANGED");
            }
            var reply = SabrWire.read(bytes, entry == null ? null : entry.sabr);
            for (var segment : reply.segments()) SabrMp4.check(segment.bytes(), segment.init());
            format = reply.format();
        }
        catch (SabrWire.Rejected failure) {
            // Playwright body reads can dispatch later segment callbacks before the initialization reply.
            if (entry == null && failure.getMessage().equals("SABR_METADATA_PENDING")) return "";
            if ("SABR_SERVER_REFUSED".equals(failure.getMessage())) refuseSabr(url);
            else rejectSabr(url);
            throw failure;
        }
        boolean changed = entry == null;
        if (entry == null) {
            if (entries.size() >= RETAINED_MANIFESTS) evictOldest();
            entry = new Entry("C" + (++nextId));
            entry.sabr = format;
            entry.manifest = new ObservedHlsManifest(ObservedHlsManifest.Kind.SABR, List.of(), List.of(),
                    format.segments(), false, BigDecimal.valueOf(format.durationMs(), 3));
            entries.put(url, entry);
        }
        String resource = redact.apply(frame);
        if (entry.frames.size() < 8) changed |= entry.frames.add(resource);
        if (entry.players.size() < 8) changed |= entry.players.add(new PlayerView(playerId, resource));
        entry.lastSeen = ++observationSequence;
        if (changed) {
            revision++;
            while (!entries.isEmpty() && UiProtocol.json(versionedSnapshot()).length() > SNAPSHOT_CHARACTERS) evictOldest();
        }
        return entry.id;
    }

    private void checkRefused(String url) {
        if (refusedSabrUrls.contains(url)) throw new SabrWire.Rejected("SABR_SERVER_REFUSED");
    }

    void refuseSabr(String url) {
        if (refusedSabrUrls.add(url)) {
            if (refusedSabrUrls.size() > RETAINED_MANIFESTS) refusedSabrUrls.removeFirst();
            revision++;
        }
        invalidateSource(url);
    }

    boolean knownSabr(String url) {
        Entry entry = entries.get(url);
        return entry != null && entry.sabr != null;
    }

    void rejectSabr(String url) {
        if (knownSabr(url)) invalidateSource(url);
    }

    private void invalidateSource(String url) {
        Entry entry = entries.get(url);
        if (entry != null && entry.lastParseValid) {
            entry.lastParseValid = false;
            if (entry.id.equals(pinnedCandidateId)) pinnedCandidateId = "";
            revision++;
        }
    }

    SabrWire.Format sabr(Choice choice) {
        Entry entry = entries.get(choice.media().toString());
        return entry != null && entry.id.equals(choice.candidateId()) ? entry.sabr : null;
    }

    Snapshot versionedSnapshot() { return new Snapshot(revision, snapshot(), evictedManifests, pinnedCandidateId, pinNotice, !refusedSabrUrls.isEmpty()); }
    long revision() { return revision; }
    void clear() { entries.clear();refusedSabrUrls.clear();evictedManifests=0;pinnedCandidateId="";pinNotice="";revision++; }

    void pin(long sourceRevision, String candidateId) {
        if(candidateId.isEmpty()) { pinnedCandidateId="";pinNotice="";revision++;return; }
        var source=sourceAtRevision(sourceRevision,candidateId);
        if(source.variants().isEmpty()||!source.metadataUsable()||source.keyTagObserved())
            throw new IllegalArgumentException("SOURCE_NOT_SELECTABLE");
        pinnedCandidateId=candidateId;pinNotice="";revision++;
    }
    private CandidateView sourceAtRevision(long sourceRevision, String candidateId) {
        var source=snapshot().stream().filter(c->c.id().equals(candidateId)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("SOURCE_NOT_AVAILABLE"));
        if(source.selectionRevision()!=sourceRevision)throw new IllegalArgumentException("SOURCE_CHANGED");
        return source;
    }
    Choice choosePinned(long sourceRevision,String candidateId,String variantId,String audioId) {
        if(!candidateId.equals(pinnedCandidateId))throw new IllegalArgumentException("SOURCE_NOT_PINNED");
        sourceAtRevision(sourceRevision,candidateId);
        // Rebase only after source-scoped validation; the frozen transfer still uses a global revision.
        return choose(revision,candidateId,variantId,audioId);
    }
    private Set<String> pinnedResources() {
        var protectedUrls=new HashSet<String>();
        entries.forEach((url,entry)->{
            if(entry.id.equals(pinnedCandidateId)) {
                protectedUrls.add(url);
                entry.manifest.variants().forEach(v->protectedUrls.add(v.uri().toString()));
                entry.manifest.audio().stream().filter(a->a.uri()!=null).forEach(a->protectedUrls.add(a.uri().toString()));
            }
        });
        return protectedUrls;
    }

    private void evictOldest() {
        var protectedUrls=pinnedResources();
        var oldest=entries.entrySet().stream().filter(e->!protectedUrls.contains(e.getKey()))
                .min(Comparator.comparingLong(e->e.getValue().lastSeen));
        if(oldest.isEmpty()) {
            // A changed pinned family alone exceeded the UI budget. Explicitly invalidate, never grow unbounded.
            pinnedCandidateId="";pinNotice="PIN_METADATA_TOO_LARGE";revision++;
            evictOldest();return;
        }
        // Retention is not permission to forget encryption evidence for a retained parent.
        preserveKeyEvidence();
        entries.remove(oldest.orElseThrow().getKey());evictedManifests++;revision++;
    }

    private void preserveKeyEvidence() {
        for (Entry entry : entries.values()) {
            if (entry.manifest == null) continue;
            entry.keyEverObserved |= entry.manifest.variants().stream().anyMatch(v -> keyObserved(v.uri()))
                    || entry.manifest.audio().stream().anyMatch(a -> a.uri()!=null && keyObserved(a.uri()));
        }
    }

    Optional<String> mediaPlaylistBody(URI uri) {
        Entry entry = entries.get(uri.toString());
        return entry == null || !entry.lastParseValid ? Optional.empty() : Optional.ofNullable(entry.mediaBody);
    }

    Choice choose(long expectedRevision, String candidateId, String variantId, String audioId) {
        if (expectedRevision != revision) throw new IllegalArgumentException("STALE_CATALOG: run catalog again");
        var root = snapshot().stream().filter(c -> c.id().equals(candidateId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("UNKNOWN_CANDIDATE"));
        if (!root.metadataUsable()) throw new IllegalArgumentException("METADATA_UNUSABLE: await a valid refresh");
        if (root.keyTagObserved()) throw new IllegalArgumentException("KEY_OBSERVED: encrypted candidates are not selectable in this spike");
        var view = root.variants().stream().filter(v -> v.id().equals(variantId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("UNKNOWN_VARIANT"));
        var item = entries.entrySet().stream().filter(e -> e.getValue().id.equals(candidateId)).findFirst().orElseThrow();
        var manifest = item.getValue().manifest;
        if (item.getValue().sabr != null || manifest.kind() == ObservedHlsManifest.Kind.MEDIA) {
            if (!"unknown".equals(audioId)) throw new IllegalArgumentException("AUDIO_UNKNOWN");
            URI playlist = URI.create(item.getKey());
            return new Choice(revision, candidateId, variantId, audioId, playlist, playlist, null, AudioSource.UNKNOWN, "unknown");
        }
        var variant = manifest.variants().get(root.variants().indexOf(view));
        URI separate = null;
        AudioSource source = AudioSource.UNKNOWN;
        if (view.audio().isEmpty()) {
            if (!"unknown".equals(audioId)) throw new IllegalArgumentException("AUDIO_UNKNOWN: explicitly use unknown, not an invented track");
        } else {
            var audio = view.audio().stream().filter(a -> a.id().equals(audioId)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("INCOMPATIBLE_AUDIO: choose an A id listed for this variant"));
            // A ids index this master's audio list, never a global registry.
            var track = manifest.audio().get(Integer.parseInt(audio.id().substring(1)) - 1);
            separate = track.uri();
            source = audio.source();
        }
        return new Choice(revision, candidateId, variantId, audioId, URI.create(item.getKey()), variant.uri(),
                separate, source, variant.resolution());
    }

    boolean isCurrent(Choice choice) {
        if (choice == null || choice.revision() != revision) return false;
        try { return choice.equals(choose(choice.revision(), choice.candidateId(), choice.variantId(), choice.audioId())); }
        catch (IllegalArgumentException rejected) { return false; }
    }

    private Set<String> childPlaylists() {
        Set<String> children = new HashSet<>();
        for (Entry entry : entries.values()) {
            entry.manifest.variants().forEach(v -> children.add(v.uri().toString()));
            entry.manifest.audio().stream().filter(a -> a.uri() != null).forEach(a -> children.add(a.uri().toString()));
        }
        return children;
    }

    List<CandidateView> snapshot() {
        var result = new ArrayList<CandidateView>();
        entries.forEach((url, entry) -> {
            ObservedHlsManifest manifest = entry.manifest;
            // Arrival order must not turn each child playlist into another independent video.
            if (manifest.kind() == ObservedHlsManifest.Kind.MEDIA && entry.observedAsChild) return;
            var variants = new ArrayList<VariantView>();
            if (entry.sabr != null && entry.lastParseValid)
                variants.add(new VariantView("V1", "unknown", 0, true, List.of(), manifest.durationSeconds(), PlaylistStatus.NOT_REQUIRED));
            if (manifest.kind() == ObservedHlsManifest.Kind.MEDIA && entry.playlistStatus == PlaylistStatus.VOD_METADATA_VALID) {
                variants.add(new VariantView("V1", "unknown", 0, true, List.of(), manifest.durationSeconds(), entry.playlistStatus));
            }
            for (int v = 0; v < manifest.variants().size(); v++) {
                var variant = manifest.variants().get(v);
                var audio = new ArrayList<AudioView>();
                for (var track : manifest.audioFor(variant)) {
                    // NAME is associated through this variant's exact AUDIO group, not page text.
                    // This untrusted display label is local-UI-only; the shareable report is an allowlist.
                    String language = track.language().matches("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*") ? track.language() : "und";
                    audio.add(new AudioView("A" + (manifest.audio().indexOf(track) + 1), language, displayName(track.name()),
                            track.uri() == null ? AudioSource.IN_BAND_DECLARED : AudioSource.SEPARATE_PLAYLIST,
                            track.uri() != null && mediaObserved(track.uri()),
                            track.uri() == null ? PlaylistStatus.NOT_REQUIRED : playlistStatus(track.uri())));
                }
                variants.add(new VariantView("V" + (v + 1), variant.resolution(), variant.bandwidth(), mediaObserved(variant.uri()), audio,
                        duration(variant.uri()), playlistStatus(variant.uri())));
            }
            boolean protectedMedia=entry.keyEverObserved
                    || manifest.variants().stream().anyMatch(v -> keyObserved(v.uri()))
                    || manifest.audio().stream().anyMatch(a -> a.uri() != null && keyObserved(a.uri()));
            boolean usable=entry.lastParseValid
                    && manifest.variants().stream().noneMatch(v -> parseRejected(v.uri()))
                    && manifest.audio().stream().noneMatch(a -> a.uri() != null && parseRejected(a.uri()));
            var selectionState=new SelectionState(manifest,usable,protectedMedia,entry.mediaBody, entry.sabr);
            if(!selectionState.equals(entry.selectionState)) { entry.selectionState=selectionState;entry.selectionRevision=++nextSelectionRevision; }
            result.add(new CandidateView(entry.id, redact.apply(url), manifest.kind(), List.copyOf(entry.frames),
                    variants, manifest.segmentCount(), protectedMedia, usable, refusedSabrUrls.contains(url),
                    List.copyOf(entry.players), entry.lastParseValid ? manifest.durationSeconds() : null,entry.selectionRevision));
        });
        return List.copyOf(result);
    }

    // URLs remain inside the worker. Match exact observed resources, never CDN host/name similarity.
    List<String> playbackSources(String player, String source, Set<String> requests, double seconds) {
        var result = new ArrayList<String>();
        for (var item : entries.entrySet()) {
            Entry root = item.getValue();
            if (!root.lastParseValid || root.keyEverObserved
                    || root.players.stream().noneMatch(p -> p.id().equals(player))) continue;
            boolean direct = item.getKey().equals(source);
            boolean matched = direct;
            if (root.sabr != null) {
                if (Math.abs(seconds - root.sabr.durationMs() / 1000.0) <= 1
                        && (direct || source.startsWith("blob:") && requests.contains(item.getKey())))
                    result.add(root.id);
                continue;
            }
            if (root.manifest.kind() == ObservedHlsManifest.Kind.MEDIA) {
                if (root.observedAsChild || root.playlistStatus != PlaylistStatus.VOD_METADATA_VALID) continue;
                matched = matchesPlayback(URI.create(item.getKey()), root, source, requests, seconds);
            }
            for (var variant : root.manifest.variants()) {
                Entry child = entries.get(variant.uri().toString());
                if (child != null && (!child.lastParseValid || child.keyEverObserved)) continue;
                if (matchesPlayback(variant.uri(), child, source, requests, seconds)) matched = true;
            }
            if (matched) result.add(root.id);
        }
        return List.copyOf(result);
    }

    private static boolean matchesPlayback(URI playlist, Entry entry, String source, Set<String> requests, double seconds) {
        var duration = entry == null ? null : entry.manifest.durationSeconds();
        if (seconds > 0 && duration != null && Math.abs(seconds-duration.doubleValue()) > Math.max(2,seconds*0.002)) return false;
        if (playlist.toString().equals(source)) return true;
        if (!source.startsWith("blob:") || requests.isEmpty()) return false;
        if (requests.contains(playlist.toString())) return true;
        if (entry == null || entry.mediaBody == null) return false;
        return entry.mediaBody.lines().map(String::strip).filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .anyMatch(line -> {
                    try { return requests.contains(playlist.resolve(line).toString()); }
                    catch (IllegalArgumentException ignored) { return false; }
                });
    }

    private boolean mediaObserved(URI uri) {
        Entry entry = entries.get(uri.toString());
        return entry != null && entry.manifest.kind() == ObservedHlsManifest.Kind.MEDIA;
    }

    private PlaylistStatus playlistStatus(URI uri) {
        Entry entry = entries.get(uri.toString());
        if (entry == null) return PlaylistStatus.NOT_OBSERVED;
        if (!entry.lastParseValid || entry.manifest.kind() != ObservedHlsManifest.Kind.MEDIA)
            return PlaylistStatus.UNSUPPORTED_OR_INVALID;
        return entry.playlistStatus;
    }

    private static PlaylistStatus playlistStatus(URI uri, String body) {
        if (body == null) return PlaylistStatus.NOT_OBSERVED;
        try {
            HlsVodPlaylist.parse(uri, body);
            return PlaylistStatus.VOD_METADATA_VALID;
        } catch (IllegalArgumentException unsupported) {
            return PlaylistStatus.UNSUPPORTED_OR_INVALID;
        }
    }

    private BigDecimal duration(URI uri) {
        Entry entry = entries.get(uri.toString());
        return entry == null || !entry.lastParseValid ? null : entry.manifest.durationSeconds();
    }

    private static String displayName(String name) {
        // Do not render controls/bidi overrides; never turn labels into HTML or links.
        String clean = name.replaceAll("[\\p{Cc}\\p{Cf}]", "").strip();
        return clean.codePoints().limit(120).collect(StringBuilder::new,
                StringBuilder::appendCodePoint, StringBuilder::append).toString();
    }

    private boolean keyObserved(URI uri) {
        Entry entry = entries.get(uri.toString());
        return entry != null && entry.keyEverObserved;
    }

    private boolean parseRejected(URI uri) {
        Entry entry = entries.get(uri.toString());
        return entry != null && !entry.lastParseValid;
    }
}
