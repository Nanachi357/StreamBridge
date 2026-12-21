package dev.streambridge.spike;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PlaybackObservationTest {
    final HlsCandidateCatalog catalog = new HlsCandidateCatalog(s -> "redacted");
    final PlaybackObservation observation = new PlaybackObservation();
    String source(String name, String frame, int duration) {
        String root="https://media.example/"+name+"/";
        String id=catalog.observe(root+"master", "https://page.example", frame,
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nvideo.m3u8");
        catalog.observe(root+"video.m3u8", "https://page.example", frame,
                "#EXTM3U\n#EXT-X-TARGETDURATION:"+duration+"\n#EXTINF:"+duration+",\npart.ts?secret\n#EXT-X-ENDLIST");
        return id;
    }
    PlaybackObservation.Video video(String id, double time, double duration, boolean paused) {
        return new PlaybackObservation.Video(id,"blob:private",time,duration,1280,720,paused);
    }
    void play(String frame, int duration) {
        observation.sample(frame,List.of(video("v1",0,duration,false)),0);
        observation.sample(frame,List.of(video("v1",1,duration,false)),1000);
    }
    @Test void playlistOrPlayEventWithoutProgressDoesNotRecommend() {
        source("film","F1",120);
        observation.request("F1","https://media.example/film/video.m3u8",0);
        observation.sample("F1",List.of(video("v1",0,120,false)),0);
        observation.sample("F1",List.of(video("v1",0,120,false)),1000);
        assertEquals("WAITING",observation.snapshot(catalog,1000).state());
    }
    @Test void advancingBlobVideoMatchesExactSegmentsAndLeaksNoUrls() {
        String id=source("film","F1",120);play("F1",120);
        observation.request("F1","https://media.example/film/part.ts?secret",900);
        var view=observation.snapshot(catalog,1000);
        assertEquals("MATCHED",view.state());assertEquals(id,view.matches().getFirst().candidateId());
        assertFalse(UiProtocol.json(view).contains("secret"));assertFalse(UiProtocol.json(view).contains("blob:"));
        assertEquals("",catalog.versionedSnapshot().pinnedCandidateId());
    }
    @Test void sameHostWrongUrlOrFrameDoesNotMatch() {
        source("film","F1",120);play("F2",120);
        observation.request("F2","https://media.example/film/video.m3u8",900);
        assertEquals("UNMATCHED",observation.snapshot(catalog,1000).state());
        play("F1",120);observation.forget("F2");
        observation.request("F1","https://media.example/film/other.ts?secret",900);
        assertEquals("UNMATCHED",observation.snapshot(catalog,1000).state());
    }
    @Test void durationRejectsAdEvenInSameFrame() {
        source("film","F1",120);play("F1",15);
        observation.request("F1","https://media.example/film/video.m3u8",900);
        assertEquals("UNMATCHED",observation.snapshot(catalog,1000).state());
    }
    @Test void directMp4AdNeverBorrowsHlsRequestsEvenWithIdenticalDuration() {
        source("film","F1",120);
        observation.request("F1","https://media.example/film/video.m3u8",900);
        for(int i=0;i<2;i++)observation.sample("F1",List.of(new PlaybackObservation.Video("v1","https://media.example/ad.mp4",i,120,1280,720,false)),i*1000);
        assertEquals("UNMATCHED",observation.snapshot(catalog,1000).state());
    }
    @Test void adRecommendationNeverChangesPinnedFilmOrItsRevision() {
        String film=source("film","F1",120),ad=source("ad","F1",15);
        var selected=catalog.snapshot().stream().filter(c->c.id().equals(film)).findFirst().orElseThrow();
        catalog.pin(selected.selectionRevision(),film);play("F1",15);
        observation.request("F1","https://media.example/ad/video.m3u8",900);
        assertEquals(ad,observation.snapshot(catalog,1000).matches().getFirst().candidateId());
        assertEquals(film,catalog.versionedSnapshot().pinnedCandidateId());
        assertDoesNotThrow(()->catalog.choosePinned(selected.selectionRevision(),film,"V1","unknown"));
    }
    @Test void multipleSourcesOrVideosRemainAmbiguous() {
        source("a","F1",120);source("b","F1",120);play("F1",120);
        observation.request("F1","https://media.example/a/video.m3u8",900);
        observation.request("F1","https://media.example/b/video.m3u8",900);
        assertEquals("AMBIGUOUS",observation.snapshot(catalog,1000).state());
        assertEquals(2,observation.snapshot(catalog,1000).matches().size());
        observation.sample("F1",List.of(video("v1",2,120,false),video("v2",0,120,false)),2000);
        observation.sample("F1",List.of(video("v1",3,120,false),video("v2",1,120,false)),3000);
        assertEquals("AMBIGUOUS",observation.snapshot(catalog,3000).state());
    }
    @Test void pauseRemovalStallNavigationAndSourceReplacementInvalidateEvidence() {
        source("film","F1",120);play("F1",120);
        observation.request("F1","https://media.example/film/video.m3u8",900);
        assertEquals("WAITING",observation.snapshot(catalog,6000).state());
        observation.sample("F1",List.of(video("v1",1,120,true)),2000);
        assertEquals("WAITING",observation.snapshot(catalog,2000).state());
        play("F1",120);
        observation.sample("F1",List.of(new PlaybackObservation.Video("v1","blob:new",2,120,1280,720,false)),2000);
        assertEquals("WAITING",observation.snapshot(catalog,2000).state());
        play("F1",120);observation.sample("F1",List.of(),2000);
        assertEquals("WAITING",observation.snapshot(catalog,2000).state());
        play("F1",120);observation.forget("F1");assertEquals("WAITING",observation.snapshot(catalog,1000).state());
    }
    @Test void staleNetworkRequestsDoNotAssociateNewPlayback() {
        source("film","F1",120);observation.request("F1","https://media.example/film/video.m3u8",0);
        observation.sample("F1",List.of(video("v1",0,120,false)),20000);
        observation.sample("F1",List.of(video("v1",1,120,false)),21000);
        assertEquals("UNMATCHED",observation.snapshot(catalog,21000).state());
    }
    @Test void pauseKeepsOnlyTheObservedMatchAndPlayerChangeRequiresFreshEvidence() {
        String first=source("one","F1",120), second=source("two","F1",120);
        play("F1",120);
        observation.request("F1","https://media.example/one/video.m3u8",1000);
        var matched=observation.snapshot(catalog,1000);
        assertEquals(first,matched.matches().getFirst().candidateId());
        observation.sample("F1",List.of(video("v1",1,120,true)),2000);
        observation.playerChanged("F2","");observation.playerChanged("F1","v2");
        var paused=observation.snapshot(catalog,200_000);
        assertEquals("PAUSED",paused.state());assertEquals(matched.matches(),paused.matches());
        assertEquals(catalog.snapshot().getFirst().selectionRevision(),paused.pausedSelectionRevision());
        observation.playerChanged("F1","");
        var searching = new PlaybackObservation.View("SEARCHING",List.of());
        assertEquals(searching,observation.snapshot(catalog,201_000));
        // The player reuses its video, blob URL and duration. Only the new requests identify episode two.
        observation.sample("F1",List.of(video("v1",0,120,false)),201_000);
        observation.sample("F1",List.of(video("v1",1,120,false)),202_000);
        var newEpisode = observation.snapshot(catalog,202_000);
        assertEquals(searching.state(),newEpisode.state());
        assertTrue(newEpisode.matches().isEmpty());
        assertEquals(1280,newEpisode.width());
        assertEquals(720,newEpisode.height());
        observation.request("F1","https://media.example/two/part.ts?secret",202_000);
        assertEquals(second,observation.snapshot(catalog,202_000).matches().getFirst().candidateId());
        observation.forget("F1");assertEquals(searching,observation.snapshot(catalog,203_000));
        observation.clear();assertEquals("WAITING",observation.snapshot(catalog,203_000).state());
    }
    @Test void pausedSnapshotIsDroppedWhenPlaylistChangesOrVideoIsReplaced() {
        String url="https://media.example/solo.m3u8";
        String body="#EXTM3U\n#EXT-X-TARGETDURATION:120\n#EXTINF:120,\na.ts\n#EXT-X-ENDLIST";
        catalog.observe(url,"https://page.example","F1",body);
        play("F1",120);observation.request("F1",url,900);
        assertEquals("MATCHED",observation.snapshot(catalog,1000).state());
        observation.sample("F1",List.of(video("v1",1,120,true)),2000);
        assertEquals("PAUSED",observation.snapshot(catalog,2000).state());
        catalog.observe(url,"https://page.example","F1",body.replace("a.ts","b.ts"));
        assertEquals(new PlaybackObservation.View("SEARCHING",List.of()),observation.snapshot(catalog,3000));
        play("F1",120);observation.request("F1",url,900);
        assertEquals("MATCHED",observation.snapshot(catalog,1000).state());
        observation.sample("F1",List.of(video("v2",0,120,true)),2000);
        assertEquals(new PlaybackObservation.View("SEARCHING",List.of()),observation.snapshot(catalog,2000));
    }
    @Test void directPlaylistSourceCanMatchWithoutRecentRequestButDASHCannot() {
        String id=source("film","F1",120);
        for(int i=0;i<2;i++)observation.sample("F1",List.of(new PlaybackObservation.Video("v1","https://media.example/film/video.m3u8",i,120,1280,720,false)),i*1000);
        assertEquals(id,observation.snapshot(catalog,1000).matches().getFirst().candidateId());
        observation.clear();play("F1",120);observation.request("F1","https://media.example/video.mpd",900);
        assertEquals("UNMATCHED",observation.snapshot(catalog,1000).state());
    }
    @Test void hugeSeekAndInvalidNumbersAreNotPlaybackEvidence() {
        source("film","F1",120);observation.sample("F1",List.of(video("v1",0,120,false)),0);
        observation.sample("F1",List.of(video("v1",100,120,false)),1000);
        assertEquals("WAITING",observation.snapshot(catalog,1000).state());
        observation.sample("F1",List.of(video("v1",Double.NaN,120,false)),2000);
        assertEquals("WAITING",observation.snapshot(catalog,2000).state());
    }
    @Test void observationsAndRequestsStayBoundedAndClearOnNewDocument() {
        source("film","F1",120);play("F1",120);
        observation.request("F1","https://media.example/film/video.m3u8",900);
        for(int i=0;i<256;i++)observation.request("F2","https://other.example/"+i,900);
        assertEquals("UNMATCHED",observation.snapshot(catalog,1000).state());
        observation.clear();
        for(int i=0;i<128;i++)play("F"+(i+1),120);
        source("last","F129",120);play("F129",120);
        observation.request("F129","https://media.example/last/video.m3u8",900);
        assertTrue(observation.snapshot(catalog,1000).matches().isEmpty());
        observation.clear();assertEquals("WAITING",observation.snapshot(catalog,1000).state());
    }
    @Test void evictionOrRejectedPlaylistInvalidatesRecommendation() {
        source("film","F1",120);play("F1",120);
        observation.request("F1","https://media.example/film/video.m3u8",900);
        assertEquals("MATCHED",observation.snapshot(catalog,1000).state());
        assertThrows(IllegalArgumentException.class,()->catalog.observe("https://media.example/film/video.m3u8","https://page.example","F1","invalid"));
        assertEquals(new PlaybackObservation.View("SEARCHING",List.of()),observation.snapshot(catalog,1000));
        catalog.clear();assertEquals(new PlaybackObservation.View("SEARCHING",List.of()),observation.snapshot(catalog,1000));
    }
}
