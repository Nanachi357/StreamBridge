package dev.streambridge.spike;

import java.util.*;

/** Bounded, advisory playback evidence. It never selects, pins or authorizes a transfer. */
final class PlaybackObservation {
    static final long FRESH_MS = 4_000, REQUEST_MS = 15_000;
    record Video(String id, String source, double time, double duration, int width, int height, boolean paused) { }
    record Match(String candidateId, String playerId, String videoId, double durationSeconds, int width, int height) { }
    record View(String state, List<Match> matches, long pausedSelectionRevision, int width, int height) {
        View(String state, List<Match> matches) { this(state, matches, 0, 0, 0); }
    }
    private record Sample(Video video, long heard, long advanced) { }
    private record Request(String player, String url, long time) { }
    private final Map<String, Map<String, Sample>> players = new LinkedHashMap<>();
    private final Deque<Request> requests = new ArrayDeque<>();
    private Match lastMatch;
    private String lastSource;
    private long sourceRevision, checkedCatalogRevision;
    private boolean searching;

    void browserSample(String player, Object[] values) {
        if (values.length == 2 && values[1] instanceof String id && (id.isEmpty() || id.matches("v[0-9]{1,6}"))) {
            playerChanged(player, id);
            return;
        }
        if (values.length != 1
                || !(values[0] instanceof List<?> list) || list.size() > 16) return;
        var samples = new ArrayList<PlaybackObservation.Video>();
        for (Object value : list) {
            if (!(value instanceof Map<?, ?> data)) continue;
            try {
                samples.add(new PlaybackObservation.Video((String)data.get("id"), (String)data.get("source"),
                        ((Number)data.get("time")).doubleValue(), ((Number)data.get("duration")).doubleValue(),
                        ((Number)data.get("width")).intValue(), ((Number)data.get("height")).intValue(),
                        !Boolean.FALSE.equals(data.get("paused"))));
            } catch (RuntimeException invalid) { /* Untrusted page evidence is never authorization. */ }
        }
        sample(player, samples, System.nanoTime()/1_000_000);
    }

    void clear() { players.clear(); requests.clear(); lastMatch = null; lastSource = null; searching = false; }
    void forget(String player) {
        players.remove(player);
        requests.removeIf(r -> r.player.equals(player));
        if (lastMatch != null && lastMatch.playerId.equals(player)) invalidateMatch();
    }
    private void invalidateMatch() { lastMatch = null; lastSource = null; searching = true; }

    // Player controls can replace an episode on the same page, even reusing the video element.
    void playerChanged(String player, String videoId) {
        if (lastMatch == null) {
            var samples = players.get(player);
            if (videoId.isEmpty() && samples != null && !samples.isEmpty()) {
                forget(player);
                searching = true;
            }
        } else if (lastMatch.playerId.equals(player) && (videoId.isEmpty() || lastMatch.videoId.equals(videoId))) {
            forget(player);
        }
    }
    void request(String player, String url, long now) {
        if (url.length() > 8192) return;
        requests.removeIf(r -> now - r.time > REQUEST_MS);
        while (requests.size() >= 256) requests.removeFirst();
        requests.addLast(new Request(player, url, now));
    }
    void sample(String player, List<Video> videos, long now) {
        if (!players.containsKey(player) && players.size() >= 128) return;
        var old = players.getOrDefault(player, Map.of());
        var next = new LinkedHashMap<String, Sample>();
        for (Video video : videos.stream().limit(16).toList()) {
            if (video.id == null || !video.id.matches("v[0-9]{1,6}") || video.source == null || video.source.length() > 8192
                    || !Double.isFinite(video.time) || video.time < 0 || !Double.isFinite(video.duration)
                    || video.duration < 0 || video.duration > 604800 || video.width < 0 || video.width > 32768
                    || video.height < 0 || video.height > 32768) continue;
            var previous = old.get(video.id);
            long advanced = -1;
            if (!video.paused && previous != null && previous.video.source.equals(video.source)) {
                // A seek or a forged play event alone is insufficient: require measured progression.
                double delta = video.time - previous.video.time;
                if (!previous.video.paused && delta > 0.02 && delta <= Math.max(2, (now - previous.heard) / 1000.0 * 4)) advanced = now;
                else if (delta >= 0 && delta <= 0.02) advanced = previous.advanced;
            }
            next.put(video.id, new Sample(video, now, advanced));
        }
        if (lastMatch != null && lastMatch.playerId.equals(player)) {
            var current = next.get(lastMatch.videoId);
            if (current == null || !lastSource.equals(current.video.source)
                    || (lastMatch.durationSeconds > 0 && Math.abs(current.video.duration - lastMatch.durationSeconds) > 1)) {
                forget(player);
            }
        }
        players.put(player, next);
    }
    View snapshot(HlsCandidateCatalog catalog, long now) {
        if (lastMatch != null && checkedCatalogRevision != catalog.revision()) {
            if (revisionOf(catalog, lastMatch) != sourceRevision) forget(lastMatch.playerId);
            checkedCatalogRevision = catalog.revision();
        }
        var matches = new ArrayList<Match>();
        int active = 0;
        int width = 0, height = 0;
        boolean lastVideoActive = false;
        for (var player : players.entrySet()) for (var sample : player.getValue().values()) {
            if (sample.video.paused || sample.advanced < 0 || now - sample.advanced > FRESH_MS || now - sample.heard > FRESH_MS) continue;
            active++;
            width = sample.video.width;
            height = sample.video.height;
            if (lastMatch != null && lastMatch.playerId.equals(player.getKey()) && lastMatch.videoId.equals(sample.video.id))
                lastVideoActive = true;
            var urls = new HashSet<String>();
            for (var r : requests) if (r.player.equals(player.getKey()) && now - r.time <= REQUEST_MS) urls.add(r.url);
            var video = sample.video;
            for (String id : catalog.playbackSources(player.getKey(), video.source, urls, video.duration)) {
                if (matches.size() < 32) matches.add(new Match(id, player.getKey(), video.id, video.duration, video.width, video.height));
            }
        }
        String state = active == 0 ? "WAITING" : matches.isEmpty() ? "UNMATCHED"
                : active == 1 && matches.size() == 1 ? "MATCHED" : "AMBIGUOUS";
        if ("MATCHED".equals(state)) {
            var match = matches.getFirst();
            if (!match.equals(lastMatch)) sourceRevision = revisionOf(catalog, match);
            checkedCatalogRevision = catalog.revision();
            lastMatch = match;
            lastSource = players.get(match.playerId).get(match.videoId).video.source;
            searching = false;
        } else if ("AMBIGUOUS".equals(state) || (active > 0 && lastMatch != null && !lastVideoActive)) {
            invalidateMatch();
        } else if (active == 0 && lastMatch != null) {
            var sample = players.get(lastMatch.playerId).get(lastMatch.videoId);
            if (sample.video.paused && sourceRevision > 0) return new View("PAUSED", List.of(lastMatch), sourceRevision, lastMatch.width, lastMatch.height);
        }
        if (searching && (active == 0 || matches.isEmpty())) state = "SEARCHING";
        return new View(state, List.copyOf(matches), 0, active == 1 ? width : 0, active == 1 ? height : 0);
    }

    private static long revisionOf(HlsCandidateCatalog catalog, Match match) {
        return catalog.snapshot().stream().filter(c -> c.id().equals(match.candidateId) && c.metadataUsable()
                && !c.keyTagObserved()).mapToLong(HlsCandidateCatalog.CandidateView::selectionRevision).findFirst().orElse(-1);
    }

    // Installed before navigation, including cross-origin child frames. No clicks, media fetches or page text.
    static final String SCRIPT = """
        (() => {
          const ids = new WeakMap(), selections = new WeakMap(); let sequence = 0, busy = false;
          const changed = id => Promise.resolve(window.__streambridgePlayback([],id)).catch(()=>{});
          document.addEventListener('change', e => {
            if (e.target instanceof HTMLSelectElement) {
              selections.set(e.target,e.target.selectedIndex);
              changed('');
            }
          },true);
          for (const event of ['emptied','loadstart']) document.addEventListener(event,e => {
            if (ids.has(e.target)) changed(ids.get(e.target));
          },true);
          setInterval(() => {
            if (busy) return;
            // Custom next-episode controls can set selectedIndex without a change event.
            if (document.querySelector('video')) for (const select of Array.from(document.querySelectorAll('select')).slice(0,16)) {
              if (selections.has(select) && selections.get(select)!==select.selectedIndex) changed('');
              selections.set(select,select.selectedIndex);
            }
            const samples = Array.from(document.querySelectorAll('video')).slice(0,16).map(v => {
              if (!ids.has(v)) ids.set(v,'v'+(++sequence));
              return {id:ids.get(v),source:(v.currentSrc||'').slice(0,8193),time:v.currentTime,
                duration:Number.isFinite(v.duration)?v.duration:0,width:v.videoWidth,height:v.videoHeight,
                paused:v.paused||v.ended};
            });
            busy = true;
            Promise.resolve(window.__streambridgePlayback(samples)).catch(()=>{}).finally(()=>{busy=false;});
          },1000);
        })();
        """;
}
