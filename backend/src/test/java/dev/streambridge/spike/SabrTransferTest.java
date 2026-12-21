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

    private record Asset(Path original, List<byte[]> fragments) {}
    private Asset generate(Path ffmpeg, int width, int height) throws Exception {
        Path file=temp.resolve(width+".mp4");
        HlsDownloadSpike.runChecked(List.of(ffmpeg.toString(),"-nostdin","-v","error","-f","lavfi","-i",
                "testsrc2=size="+width+"x"+height+":rate=12","-f","lavfi","-i","sine=frequency=733:sample_rate=48000",
                "-t","6","-c:v","libx264","-crf","32","-bf","0","-g","24","-sc_threshold","0",
                "-c:a","aac","-movflags","+empty_moov+frag_keyframe+default_base_moof",file.toString()),
                temp.resolve("generator.log"),30000);
        var boxes=ByteBuffer.wrap(Files.readAllBytes(file));
        var fragments=new ArrayList<byte[]>();
        var fragment=new ByteArrayOutputStream();
        while(boxes.hasRemaining()) {
            int start=boxes.position(), size=boxes.getInt();
            assertTrue(size>=8 && size<=boxes.capacity()-start);
            String type=new String(boxes.array(),start+4,4,StandardCharsets.US_ASCII);
            if(type.equals("moof")) { fragments.add(fragment.toByteArray()); fragment.reset(); }
            if(!type.equals("mfra")) fragment.write(boxes.array(),start,size);
            boxes.position(start+size);
        }
        fragments.add(fragment.toByteArray());
        assertEquals(4,fragments.size());
        return new Asset(file,fragments);
    }

    private static final String PLAYER = """
        <select id="quality"><option value="1">180p</option><option value="2">360p</option></select>
        <button id="play">Play</button><main></main>
        <script>
        play.onclick=async()=>{
          const main=document.querySelector('main'),q=Number(quality.value),chunks=[];
          main.replaceChildren();
          for(const cursor of [0,2000,4000]){
            const time=cursor<128?[cursor]:[(cursor&127)|128,cursor>>7];
            const r=await fetch('/rendition/'+q,{method:'POST',body:new Uint8Array([32,...time,138,1,2,8,q])});
            const data=new Uint8Array(await r.arrayBuffer());let i=0;
            function uint(){
              const a=data[i++];if(a<128)return a;
              if(a<192)return (a&63)+64*data[i++];
              if(a<224)return (a&31)+32*data[i++]+8192*data[i++];
              throw Error('fixture reply too large');
            }
            while(i<data.length){const type=uint(),len=uint();if(type===21)chunks.push(data.slice(i+1,i+len));i+=len}
          }
          const video=document.createElement('video');video.muted=true;main.append(video);
          video.src=URL.createObjectURL(new Blob(chunks,{type:'video/mp4'}));await video.play();
        };
        </script>
        """;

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

    private static final class Site implements AutoCloseable {
        final HttpServer server;
        final List<Integer> requests=new CopyOnWriteArrayList<>();
        volatile int reject;
        Site(Map<Integer,Asset> assets) throws IOException {
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/", exchange->{
                try(exchange) {
                    String path=exchange.getRequestURI().getPath();
                    int status=200;
                    byte[] body;
                    if(path.startsWith("/rendition/")) {
                        int quality=Integer.parseInt(path.substring("/rendition/".length()));
                        byte[] request=exchange.getRequestBody().readNBytes(20);
                        int seq=0;
                        for(int i=1;i<=3;i++) if(Arrays.equals(request,
                                concat(number(4,(i-1)*STEP),field(17,number(1,quality))))) seq=i;
                        if(!exchange.getRequestMethod().equals("POST") || seq==0){status=400;body=new byte[0];}
                        else {
                            requests.add(seq);
                            var fragments=assets.get(quality).fragments();
                            if(reject==403 && seq==2){status=403;body=new byte[0];}
                            else if(reject==44 && seq==2) body=part(44,new byte[0]);
                            else if(reject==58 && quality==2 && seq==2) body=concat(policy(),part(52,new byte[0]),part(58,number(1,3)));
                            else if(reject==302 && seq==2) {
                                status=302;
                                exchange.getResponseHeaders().set("Location", "/rendition/1");
                                body=new byte[0];
                            } else if(reject==3 && seq==2) body=segment(quality,3,fragments.get(2));
                            else body=concat(policy(),seq==1?concat(metadata(quality),segment(quality,0,fragments.getFirst())):new byte[0],
                                    segment(quality,seq,fragments.get(seq)));
                        }
                        exchange.getResponseHeaders().set("Content-Type","application/vnd.yt-ump");
                    } else {
                        body=text(PLAYER);exchange.getResponseHeaders().set("Content-Type","text/html");
                    }
                    exchange.sendResponseHeaders(status,body.length); exchange.getResponseBody().write(body);
                }
            });
            server.start();
        }
        String url(){return "http://127.0.0.1:"+server.getAddress().getPort();}
        public void close(){server.stop(0);}
    }
    private static final class Outcome implements TransferFeedback {
        Path file;
        String failure;
        boolean cleaned;
        public void file(Path value){file=value;}
        public void failure(String code){failure=code;}
        public void cleanupComplete(){cleaned=true;}
    }
    private String decodedHash(Path ffmpeg, Path file, String map) throws Exception {
        Path log=temp.resolve("digest.txt");
        HlsDownloadSpike.runChecked(List.of(ffmpeg.toString(),"-nostdin","-v","error","-i",file.toString(),
                "-map",map,"-f","hash","-hash","sha256","-"),log,30000);
        String hash=Files.readString(log).strip();
        assertTrue(hash.matches("SHA256=[0-9a-f]{64}"), hash);
        return hash;
    }

    @Test void playSelectsRenditionAndDownloadsEveryFrameAndAudioSampleOrStopsOnDenial() throws Exception {
        assumeTrue("1".equals(System.getenv("STREAMBRIDGE_UI_BROWSER_CHECK"))
                && System.getenv("STREAMBRIDGE_FFMPEG_DIR")!=null);
        Path tools=Path.of(System.getenv("STREAMBRIDGE_FFMPEG_DIR"));
        var generator=HlsDownloadSpike.executable(Path.of(System.getenv().getOrDefault("STREAMBRIDGE_FIXTURE_FFMPEG_DIR",tools.toString())),"ffmpeg.exe");
        var assets=Map.of(1,generate(generator,320,180),2,generate(generator,640,360));
        try(var site=new Site(assets);
            var pw=Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD","1")));
            var browser=ChromiumLaunch.launch(pw.chromium(),true);
            var context=browser.newContext();
            var transport=new BoundedResourceFetcher(uri->{
                if(!uri.toString().startsWith(site.url()+"/rendition/"))throw new IOException("Unexpected fixture URL");
                return new InetAddress[]{InetAddress.getByName("127.0.0.1")};
            })) {
            var playback=new PlaybackObservation();
            var catalog=new HlsCandidateCatalog(s->"fixture");
            var unmatchedPlayback=new PlaybackObservation();
            var emptyCatalog=new HlsCandidateCatalog(s->"fixture");
            context.exposeBinding("__streambridgePlayback",(source,args)->{
                playback.browserSample("player",args);
                unmatchedPlayback.browserSample("player",args);
                return null;
            });
            context.addInitScript(PlaybackObservation.SCRIPT);
            context.onRequest(req->playback.request("player",req.url(),System.nanoTime()/1_000_000));
            var page=context.newPage();
            var lifecycle=new DiscoveryPageLifecycle(page,new DiscoveryActivity(System.nanoTime(),0));
            context.onRequestFinished(req->{
                var r=req.response();
                if(r!=null && "POST".equals(req.method()) && "SABR".equals(RealDiscoverySpike.mediaKind(r.url(),r.headerValue("content-type"))))
                    try { catalog.observeSabr(r.url(),r.frame().url(),"player",BrowserManifestBody.read(r)); }
                    catch(SabrWire.Rejected failure) { if(!"SABR_SERVER_REFUSED".equals(failure.getMessage())) throw failure; }
            });
            page.navigate(site.url());
            for(int q : List.of(1,2)) {
                page.locator("select").selectOption(Integer.toString(q));
                page.locator("button").click();
                int height=q*180;
                page.waitForCondition(()->{
                    var view=playback.snapshot(catalog,System.nanoTime()/1_000_000);
                    return view.state().equals("MATCHED") && view.matches().getFirst().height()==height;
                },new Page.WaitForConditionOptions().setTimeout(9500));
                var active=playback.snapshot(catalog,System.nanoTime()/1_000_000);
                assertEquals(height,active.height());
                assertEquals(q*320,active.width());
                var unmatched=unmatchedPlayback.snapshot(emptyCatalog,System.nanoTime()/1_000_000);
                assertEquals(active.height(),unmatched.height());
                assertTrue(unmatched.matches().isEmpty());
                var match=active.matches().getFirst();
                var candidate=catalog.snapshot().stream().filter(c->c.id().equals(match.candidateId())).findFirst().orElseThrow();
                catalog.pin(candidate.selectionRevision(),candidate.id());
                var choice=catalog.choosePinned(candidate.selectionRevision(),candidate.id(),"V1","unknown");
                var plan=HlsTransferPlan.build(catalog,choice);
                assertEquals(q,plan.sabr().itag());
                String resolution=match.width()+"x"+match.height();
                assertEquals(q*320+"x"+height,resolution);
                for(int reject : q==1?List.of(0):List.of(0,403,44,58,302,3)) {
                    Path report=Files.createDirectory(temp.resolve("run-"+q+"-"+reject));
                    site.reject=reject;
                    site.requests.clear();
                    var out=new Outcome();
                    var result=SabrTransfer.run(plan,resolution,report,tools,transport,review->true,out);
                    assertTrue(out.cleaned);
                    if(reject==0) {
                        assertEquals(RealHlsSampleProbe.Result.SUCCESS,result,out.failure);
                        assertEquals(List.of(1,2,3),site.requests);
                        for (String track : List.of("0:v:0","0:a:0"))
                            assertEquals(decodedHash(generator,assets.get(q).original(),track),decodedHash(generator,out.file,track));
                    } else {
                        assertEquals(RealHlsSampleProbe.Result.FAILED,result);
                        String expected = switch (reject) {
                            case 403 -> "HTTP_STATUS_403";
                            case 44,58 -> "SABR_SERVER_REFUSED";
                            case 302 -> "REDIRECT_LIMIT";
                            default -> "SABR_UNSUPPORTED_RESPONSE";
                        };
                        assertEquals(expected,out.failure);
                        assertEquals(List.of(1,2),site.requests);
                        assertNull(out.file);
                        try(var files=Files.walk(report)){assertTrue(files.noneMatch(Files::isRegularFile));}
                    }
                }
            }
            var selected=catalog.snapshot().stream().filter(c->c.id().equals(catalog.versionedSnapshot().pinnedCandidateId())).findFirst().orElseThrow();
            var previous=catalog.choosePinned(selected.selectionRevision(),selected.id(),"V1","unknown");
            site.reject=58;
            page.evaluate("fetch('/rendition/2',{method:'POST',body:new Uint8Array([32,208,15,138,1,2,8,2])}).then(r=>r.arrayBuffer()).then(()=>true)");
            page.waitForCondition(()->catalog.versionedSnapshot().serverRefusalObserved());
            assertTrue(lifecycle.accepts(lifecycle.generation()));
            assertFalse(catalog.isCurrent(previous));
            assertEquals("",catalog.versionedSnapshot().pinnedCandidateId());
            assertTrue(catalog.snapshot().stream().anyMatch(c->c.id().equals(selected.id()) && c.serverRefused() && !c.metadataUsable()));
            var alternate=catalog.snapshot().stream().filter(c->!c.id().equals(selected.id()) && c.metadataUsable()).findFirst().orElseThrow();
            catalog.pin(alternate.selectionRevision(),alternate.id());
            var manual=catalog.choosePinned(alternate.selectionRevision(),alternate.id(),"V1","unknown");
            catalog.refuseSabr(previous.media().toString());
            assertTrue(catalog.isCurrent(manual));
            var out=new Outcome();
            var result=SabrTransfer.run(HlsTransferPlan.build(catalog,manual),"unknown",
                    Files.createDirectory(temp.resolve("manual")),tools,transport,review->true,out);
            assertEquals(RealHlsSampleProbe.Result.SUCCESS,result,out.failure);
            for (String track : List.of("0:v:0","0:a:0"))
                assertEquals(decodedHash(generator,assets.get(1).original(),track),decodedHash(generator,out.file,track));
        }
    }
}
