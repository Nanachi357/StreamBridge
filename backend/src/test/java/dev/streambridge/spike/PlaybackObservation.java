package dev.streambridge.spike;

import java.util.*;

/** Bounded, advisory playback evidence. It never selects, pins or authorizes a transfer. */
final class PlaybackObservation {
    static final long FRESH_MS = 4_000, REQUEST_MS = 15_000;
    record Video(String id, String source, double time, double duration, int width, int height, boolean paused) { }
    record Match(String candidateId, String playerId, String videoId, double durationSeconds, int width, int height) { }
    record View(String state, List<Match> matches) { }
    private record Sample(Video video, long heard, long advanced) { }
    private record Request(String player, String url, long time) { }
    private final Map<String, Map<String, Sample>> players = new LinkedHashMap<>();
    private final Deque<Request> requests = new ArrayDeque<>();

    void clear() { players.clear(); requests.clear(); }
    void forget(String player) { players.remove(player); requests.removeIf(r -> r.player.equals(player)); }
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
        players.put(player, next);
    }
    View snapshot(HlsCandidateCatalog catalog, long now) {
        var matches = new ArrayList<Match>();
        int active = 0;
        for (var player : players.entrySet()) for (var sample : player.getValue().values()) {
            if (sample.video.paused || sample.advanced < 0 || now - sample.advanced > FRESH_MS || now - sample.heard > FRESH_MS) continue;
            active++;
            var urls = new HashSet<String>();
            for (var r : requests) if (r.player.equals(player.getKey()) && now - r.time <= REQUEST_MS) urls.add(r.url);
            var video = sample.video;
            for (String id : catalog.playbackSources(player.getKey(), video.source, urls, video.duration)) {
                if (matches.size() < 32) matches.add(new Match(id, player.getKey(), video.id, video.duration, video.width, video.height));
            }
        }
        String state = active == 0 ? "WAITING" : matches.isEmpty() ? "UNMATCHED"
                : active == 1 && matches.size() == 1 ? "MATCHED" : "AMBIGUOUS";
        return new View(state, List.copyOf(matches));
    }

    // Installed before navigation, including cross-origin child frames. No clicks, media fetches or page text.
    static final String SCRIPT = """
        (() => {
          const ids = new WeakMap(); let sequence = 0, busy = false;
          setInterval(() => {
            if (busy) return;
            const samples = Array.from(document.querySelectorAll('video')).slice(0,16).map(v => {
              if (!ids.has(v)) ids.set(v,'v'+(++sequence));
              return {id:ids.get(v),source:(v.currentSrc||'').slice(0,8193),time:v.currentTime,
                duration:Number.isFinite(v.duration)?v.duration:0,width:v.videoWidth,height:v.videoHeight,
                paused:v.paused||v.ended||v.readyState<2};
            });
            busy = true;
            Promise.resolve(window.__streambridgePlayback(samples)).catch(()=>{}).finally(()=>{busy=false;});
          },1000);
        })();
        """;
}
