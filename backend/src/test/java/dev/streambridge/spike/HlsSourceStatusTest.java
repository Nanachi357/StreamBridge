package dev.streambridge.spike;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static dev.streambridge.spike.HlsCandidateCatalog.PlaylistStatus.*;
import static org.junit.jupiter.api.Assertions.*;

/** Status uses the same parser as transfer planning, without network or media requests. */
class HlsSourceStatusTest {
    private static final String ROOT = "https://example.org/master?private-token";
    private static final String MEDIA = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nsegment.ts\n#EXT-X-ENDLIST\n";
    private static final String MASTER = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nvideo.m3u8\n";
    private final HlsCandidateCatalog catalog = new HlsCandidateCatalog(ignored -> "redacted");

    private HlsCandidateCatalog.CandidateView source() {
        return catalog.snapshot().stream().filter(c -> c.id().equals("C1")).findFirst().orElseThrow();
    }

    @Test void missingThenValidPlaylistUpdatesStatusWithoutResettingPinnedChoice() {
        catalog.observe(ROOT, ROOT, MASTER);
        long revision = source().selectionRevision();
        catalog.pin(revision, "C1");
        assertEquals(NOT_OBSERVED, source().variants().getFirst().playlistStatus());
        catalog.observe("https://example.org/video.m3u8", ROOT, MEDIA);
        assertEquals(VOD_METADATA_VALID, source().variants().getFirst().playlistStatus());
        assertEquals(revision, source().selectionRevision());
        var choice = catalog.choosePinned(revision, "C1", "V1", "unknown");
        assertEquals(HlsTransferPlan.Stage.NEEDS_PREFLIGHT, HlsTransferPlan.build(catalog, choice).stage());
        assertFalse(UiProtocol.json(catalog.versionedSnapshot()).contains("private-token"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"live", "map", "byterange", "duration", "target", "version", "key-none"})
    void rejectedTransferMetadataIsNeverPresentedAsValid(String scenario) {
        String body = switch (scenario) {
            case "live" -> MEDIA.replace("#EXT-X-ENDLIST\n", "");
            case "map" -> MEDIA.replace("#EXTINF", "#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF");
            case "byterange" -> MEDIA.replace("segment.ts", "#EXT-X-BYTERANGE:100@0\nsegment.ts");
            case "duration" -> MEDIA.replace("#EXTINF:4,", "#EXTINF:bad,");
            case "target" -> MEDIA.replace("#EXT-X-TARGETDURATION:4\n", "");
            case "version" -> MEDIA.replace("#EXTM3U", "#EXTM3U\n#EXT-X-VERSION:99");
            case "key-none" -> MEDIA.replace("#EXTINF", "#EXT-X-KEY:METHOD=NONE\n#EXTINF");
            default -> throw new AssertionError(scenario);
        };
        catalog.observe(ROOT, ROOT, MASTER);
        catalog.observe("https://example.org/video.m3u8", ROOT, body);
        assertTrue(source().metadataUsable()); // Display metadata and transfer support are different checks.
        assertEquals(UNSUPPORTED_OR_INVALID, source().variants().getFirst().playlistStatus());
        var choice = catalog.choose(catalog.revision(), "C1", "V1", "unknown");
        assertThrows(IllegalArgumentException.class, () -> HlsTransferPlan.build(catalog, choice));
        catalog.observe("https://example.org/video.m3u8", ROOT, MEDIA);
        assertEquals(VOD_METADATA_VALID, source().variants().getFirst().playlistStatus());
    }

    @Test void separateAudioStatusIsScopedAndInBandAudioNeedsNoOtherPlaylist() {
        String master = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"g\",NAME=\"Separate\",URI=\"audio.m3u8\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"g\",NAME=\"In-band\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO=\"g\"\nvideo.m3u8\n";
        catalog.observe(ROOT, ROOT, master);
        catalog.observe("https://example.org/video.m3u8", ROOT, MEDIA);
        catalog.observe("https://other.example/audio.m3u8", ROOT, MEDIA);
        assertEquals(NOT_OBSERVED, source().variants().getFirst().audio().getFirst().playlistStatus());
        assertEquals(NOT_REQUIRED, source().variants().getFirst().audio().get(1).playlistStatus());
        catalog.observe("https://example.org/audio.m3u8", ROOT, MEDIA.replace("#EXT-X-ENDLIST\n", ""));
        assertEquals(UNSUPPORTED_OR_INVALID, source().variants().getFirst().audio().getFirst().playlistStatus());
        catalog.observe("https://example.org/audio.m3u8", ROOT, MEDIA);
        assertEquals(VOD_METADATA_VALID, source().variants().getFirst().audio().getFirst().playlistStatus());
    }

    @Test void malformedRefreshAndWrongPlaylistKindNeverReuseSuccessfulStatus() {
        catalog.observe(ROOT, ROOT, MASTER);
        catalog.observe("https://example.org/video.m3u8", ROOT, MEDIA);
        assertThrows(IllegalArgumentException.class, () -> catalog.observe("https://example.org/video.m3u8", ROOT, "bad"));
        assertFalse(source().metadataUsable());
        assertEquals(UNSUPPORTED_OR_INVALID, source().variants().getFirst().playlistStatus());
        catalog.observe("https://example.org/video.m3u8", ROOT, MASTER);
        assertEquals(UNSUPPORTED_OR_INVALID, source().variants().getFirst().playlistStatus());
        catalog.observe("https://example.org/video.m3u8", ROOT, MEDIA);
        assertTrue(source().metadataUsable());
        assertEquals(VOD_METADATA_VALID, source().variants().getFirst().playlistStatus());
    }
}
