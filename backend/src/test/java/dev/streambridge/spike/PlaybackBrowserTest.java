package dev.streambridge.spike;

import com.microsoft.playwright.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PlaybackBrowserTest {
    @Test void observesActualPlaybackInChildFrameThenPauseAndRemovalWithoutPageText() {
        assumeTrue("1".equals(System.getenv("STREAMBRIDGE_UI_BROWSER_CHECK")));
        try (var pw=Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD","1")));
             var browser=ChromiumLaunch.launch(pw.chromium(),true)) {
            var context=browser.newContext();
            var samples=new ArrayList<Map<?,?>>();
            var batchSize=new java.util.concurrent.atomic.AtomicInteger(-1);
            context.exposeBinding("__streambridgePlayback",(source,args)-> {
                if (source.frame().url().contains("player.example")) {
                    batchSize.set(((List<?>)args[0]).size());
                    for(Object value:(List<?>)args[0]) samples.add((Map<?,?>)value);
                }
                return null;
            });
            context.addInitScript(PlaybackObservation.SCRIPT);
            context.route("**/*",route->route.fulfill(new Route.FulfillOptions().setContentType("text/html").setBody(
                    route.request().url().contains("player.example") ? "<video muted></video><canvas width=320 height=180></canvas>"
                    : "<p>Private title is not observation data</p><iframe src='https://player.example/watch'></iframe>")));
            var page=context.newPage();page.navigate("https://page.example/");
            var frame=page.frames().stream().filter(f->f.url().contains("player.example")).findFirst().orElseThrow();
            frame.evaluate("""
                async () => {const c=document.querySelector('canvas'),v=document.querySelector('video');
                window.paint=setInterval(()=>{c.getContext('2d').fillStyle='#'+Math.floor(Math.random()*16777215).toString(16).padStart(6,'0');c.getContext('2d').fillRect(0,0,320,180)},50);
                v.srcObject=c.captureStream(20);await v.play();}
                """);
            long deadline=System.nanoTime()+10_000_000_000L;
            while(samples.stream().noneMatch(s->Boolean.FALSE.equals(s.get("paused"))&&((Number)s.get("time")).doubleValue()>1)&&System.nanoTime()<deadline) page.waitForTimeout(100);
            assertTrue(samples.stream().anyMatch(s->Boolean.FALSE.equals(s.get("paused"))&&((Number)s.get("time")).doubleValue()>1));
            assertEquals(Set.of("id","source","time","duration","width","height","paused"),samples.getLast().keySet());
            frame.evaluate("() => document.querySelector('video').pause()");
            deadline=System.nanoTime()+5_000_000_000L;
            while(!Boolean.TRUE.equals(samples.getLast().get("paused"))&&System.nanoTime()<deadline)page.waitForTimeout(100);
            assertEquals(true,samples.getLast().get("paused"));
            frame.evaluate("() => {document.querySelector('video').srcObject.getTracks().forEach(t=>t.stop());clearInterval(window.paint);document.querySelector('video').remove()}");
            deadline=System.nanoTime()+5_000_000_000L;
            while(batchSize.get()!=0&&System.nanoTime()<deadline)page.waitForTimeout(100);
            assertEquals(0,batchSize.get());
        }
    }
}
