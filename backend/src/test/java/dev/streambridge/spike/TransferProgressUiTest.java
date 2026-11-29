package dev.streambridge.spike;

import com.microsoft.playwright.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Headless DOM checks for native progress semantics and validated recovery submission. */
class TransferProgressUiTest {
    @TempDir Path root;

    @Test void progressAndRecoveryUseRealHtmlSemantics() throws Exception {
        assumeTrue("1".equals(System.getenv("STREAMBRIDGE_UI_BROWSER_CHECK")));
        var session = new LocalUiSession(root, (url, dir, browser) -> { throw new AssertionError("No real worker"); });
        try (var app = new LocalUiSpike(session);
             var playwright = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = ChromiumLaunch.launch(playwright.chromium(), true)) {
            var page = browser.newPage();page.setDefaultTimeout(10_000);
            page.navigate(app.launchUrl());
            page.waitForFunction("() => !document.querySelector('#start').disabled");
            int version = 100;
            for (String phase : new String[]{"FETCHING", "PROBING", "FETCHING", "REMUXING", "VERIFYING", "SAVING"}) {
                page.evaluate("json => display(JSON.parse(json))", UiProtocol.json(Map.of("version",version++,"status","RUNNING","phase",phase,
                        "workerAlive",!phase.equals("SAVING"),"progress",Map.of("completed",5,"total",10,"bytes",1024))));
                assertTrue(page.locator("#progress").isVisible());
                assertEquals(phase.equals("FETCHING") ? "50" : null, page.locator("#progress").getAttribute("value"));
                assertTrue(page.locator("#result").isHidden());
                assertFalse(page.locator("#transfer-detail").innerText().isBlank());
            }
            page.evaluate("json => display(JSON.parse(json))", UiProtocol.json(Map.of("version",version++,"status","FAILED","phase","FINISHED",
                    "workerAlive",false,"error","OUTPUT_SAVE_FAILED")));
            assertTrue(page.locator("#progress").isHidden());
            assertTrue(page.locator("#choose-folder").isEnabled());
            var starts = new AtomicInteger();
            page.route("**/api/start",route->{
                starts.incrementAndGet();
                assertEquals("https://example.org/video",UiProtocol.object(route.request().postData()).get("url"));
                route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                        .setBody("{\"version\":200,\"phase\":\"STARTING\",\"status\":\"RUNNING\",\"workerAlive\":true}"));
            });
            page.locator("#page-url").fill("");page.locator("#restart-search").click();
            assertEquals(false,page.locator("#page-url").evaluate("el => el.validity.valid"));
            assertEquals(0,starts.get());
            for(int width : new int[]{390,1200}) {
                page.setViewportSize(width,900);
                assertEquals(true,page.evaluate("() => document.documentElement.scrollWidth <= innerWidth"));
            }
            page.locator("#page-url").fill("https://example.org/video");page.locator("#restart-search").click();
            page.waitForFunction("() => document.querySelector('#recovery').hidden");
            assertEquals(1,starts.get());
        }
    }
}
