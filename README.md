# StreamBridge

An experimental local Windows application for discovering media requested by a
browser and saving supported HLS video as MP4. Created and maintained by
[Vladyslav Ponomarenko (Nanachi357)](https://github.com/Nanachi357).

**Experimental alpha.** See [Releases](https://github.com/Nanachi357/StreamBridge/releases)
for published Windows installers and their matching source materials. Until a
release is listed, use the development instructions below.
The published prerelease is [v0.1.0-alpha.2](https://github.com/Nanachi357/StreamBridge/releases/tag/v0.1.0-alpha.2).
Source builds can contain newer changes that are not yet in that installer.
Use only content you own or are authorized to save. DRM, authentication,
paywalls, CAPTCHA and access-control bypasses are outside the project scope.

## What works

- A Windows launcher opens a local web UI in your chosen/default browser.
- Discovery opens the same browser as the UI (Google Chrome or Microsoft Edge on Windows),
  in a separate window with an isolated temporary profile. Start the intended video
  or switch players/episodes there to generate media requests.
  The UI names the browser selected for the current operation and distinguishes
  startup, page loading, playlist processing and waiting for player actions.
  Waiting hints differ for empty and populated source lists; disconnected UI
  state is explicitly marked as stale.
- Source cards show requesting frames, declared qualities, associated audio and
  observed duration. Sources are not automatically classified as content or ads.
  Each card explains missing playlist data, metadata readiness or incompatibility.
  Readiness describes observed playlist structure, not verified media availability;
  missing playlists can still be requested through **Check selection**.
- Playback-aware selection (source builds after alpha.2): start the intended video
  in the discovery window. Advancing playback is correlated with exact observed
  HLS playlist/segment requests in that frame; duration helps reject unrelated ads.
  Choose the suggested source explicitly, then select quality/audio as usual.
  Multiple possible matches remain ambiguous, and unsupported playback is explained.
  Pausing keeps the last uniquely matched source available for selection. When the
  player changes episode or replaces that video, StreamBridge looks for a new match.
  A confirmed selection stays pinned until the user changes it or its source becomes
  unavailable. Playback suggestions cannot reliably distinguish content from ads.
  Full downloads still start at the beginning.
- Development builds recognize a finite, unencrypted SABR/UMP profile. Select a
  quality in the site's player, press Play and confirm the matching source. Each
  rendition needs its own endpoint and fragmented MP4 containing AVC video and AAC audio.
  The server must accept stateless requests for a format and start time.
  The UI shows the decoded frame dimensions when one video is playing, even
  while discovery is still looking for a match. StreamBridge reads UMP playback
  start and resume buffering hints. During discovery, a refusal disables that source.
  You can select another observed source manually, even without a Play match. A
  refusal during download stops that transfer without switching sources.
  The download starts at zero and checks both tracks before saving. Redirects,
  unsupported protection messages and gaps stop the transfer. Separate
  audio/video renditions, authenticated sessions and SABR previews are outside
  this first profile. Browser discovery can inspect uncompressed UMP replies up
  to 256 KiB when the browser reports their size. Transfer limits are 8 MiB per
  reply, 512 MiB total and 10,000 media segments. The wire fields follow the
  [community protocol definitions](https://github.com/LuanRT/googlevideo/tree/5919ac856c999092e45ab500f526c7e0ff15b413/protos/video_streaming).
- On Windows, development builds also offer **Зберегти з відтворення у звичайному Chrome**.
  Enter the public page URL, confirm the media ID and play the video from the beginning.
  This mode opens an isolated Google Chrome profile. The player makes its normal requests.
  StreamBridge reads Chrome events through a local pipe in memory and stages only media
  fragments for the confirmed ID. It saves an MP4 after receiving continuous video
  and audio tracks. Closing Chrome early or cancelling discards temporary media.
  The optional **Прискорити завантаження перемотуванням** checkbox uses Windows
  PowerShell and UI Automation to locate a playback slider in this Chrome window.
  Keep the player visible. For videos over two minutes, StreamBridge can seek within
  the already received portion of both tracks. If the slider is unavailable or the
  player stops responding to seeks, playback can continue at normal speed.
  For compatible AV1 and Opus/AAC streams, FFmpeg decodes groups of fragments during
  collection. StreamBridge checks the selected sequence and compares ordered packet
  hashes with the final MP4. For incompatible groups it decodes the final file instead.
  This mode handles finite, clear SABR/UMP media and requires FFmpeg with the MOV, Matroska
  and concat demuxers and the MP4 muxer. Parallel checks use the framehash muxer
  and av1_metadata bitstream filter. AV1 video also requires a software decoder
  (libdav1d or libaom-av1). The [development FFmpeg recipe](native/ffmpeg/README.md)
  includes libdav1d and these formats. The published alpha.2 tools predate this mode.
  A session accepts up to 4 GiB of selected fragments and 30,000 fragment files.
  Set `STREAMBRIDGE_FFMPEG_DIR` to the directory containing those FFmpeg and FFprobe
  executables when the default media tools lack these features.
- Search continues until selection, cancellation or a browser lifecycle/error
  event ends it. There is no three-minute observation limit or cumulative
  24-playlist stop. Bounded caches and individual request timeouts still apply;
  the selected source is pinned against ordinary cache eviction.
- Supported finite, unencrypted HLS/MPEG-TS streams can be downloaded, including
  separate audio announced by the master playlist, and remuxed locally with FFmpeg.
  A standalone VOD playlist offers one original stream. It can be selected
  manually or from a playback match. Its resolution and bitrate are not declared.
  Video without audio is supported when no audio rendition is declared/selected;
  an explicitly selected audio rendition must be present in the acquired media.
- Optional preview defaults to five seconds. Expand its settings to change the
  duration, up to the shortest selected track. Stream copy preserves encoded
  quality; packet boundaries can slightly extend the actual duration.
- Declared dimensions are checked against the video stream reported by FFprobe
  before publishing a preview or completed file. A mismatch fails explicitly;
  it is never repaired by upscaling. A preview resolution mismatch blocks full confirmation.
  Undeclared resolution remains unknown; this check does not establish the visual
  detail of the source or detect every mid-stream resolution change.
- Progress, cancellation, remembered output directory and collision-safe names
  (`video.mp4`, `video (1).mp4`, ...) are available. Windows Downloads is the default.
  Download percentages count acquired segments, not overall file completion.
  Track checks, MP4 assembly, full verification and saving have separate status
  explanations without estimated percentages. Connection loss marks counters as
  last-known. Failures offer relevant recovery guidance and an explicit new search;
  interrupted downloads do not resume and require a new selection and confirmation.

## Current limits

- Windows 11 x64 with installed **Google Chrome Stable or Microsoft Edge Stable** is the application target.
  Open the UI in the browser you want to use for discovery. The authenticated start request's
  User-Agent selects an allowlisted Playwright channel (`chrome` or `msedge`); it never supplies
  an executable path. Unsupported browsers are rejected, and launch failure does not switch browsers.
  StreamBridge neither bundles nor downloads a browser. See the
  [installer acceptance procedure](docs/private-installer.md).
- One operation at a time; no persistence or resume of jobs after restart.
- Passive discovery sees requests the player actually makes, not every possible
  source. Switching a player, quality or episode may reveal additional sources.
- HLS support is a restricted subset: no encrypted segments, fMP4 initialization
  maps, byte ranges or general discontinuity handling. The media parser caps a
  playlist at 10,000 segments. Full download currently limits each media segment
  to **8 MiB**, independently of total video size. A larger segment fails with
  `SEGMENTS_SELECTED_VARIANT_TOO_LARGE`; an advertised quality can therefore be
  discoverable but unsupported for download. Preview has a separate per-resource
  budget and may fail independently. DASH, arbitrary direct MP4 and YouTube downloads
  are not implemented by the current acquisition path.
- **Compressed browser manifests are skipped before reading decoded bodies into
  Java.** The UI reports this; some players may yield fewer or no sources. This
  reduces application-side memory risk but does not bound Chromium's own memory.
- Each preview shares a budget of 128 requests, 128 MiB of media bodies and two
  minutes of work across tracks, redirects, remux and probe. Cleanup may take extra
  time. Large previews can be rejected; full download needs separate confirmation.
  Repeated previews have separate budgets.
- Private/local destinations and nonstandard ports are blocked during discovery
  and acquisition. Sites requiring unsupported browser networking may not work.
- Discovery suppresses empty-profile Google account lookup, speculative search
  connections and server-assisted autofill. This is not a Google-domain blocker:
  websites can still request Google resources, and account cookies can permit
  account-service calls. See the [browser policy and verification limits](docs/browser-network-policy.md).
- Hard crashes can leave temporary files and logs. Do not delete working files
  while an operation is active. There is no automatic updater.

See [SECURITY.md](SECURITY.md) for protection boundaries and reporting guidance.

## Build and test from source

Install a full **Eclipse Temurin JDK 21** and set `JAVA_HOME` to it. CI uses
**21.0.13+9**; EXE packaging requires that exact build. Gradle 9.1.0 is supplied through
the wrapper; the first build needs Internet access. Node.js **24.22.1** is used to run
UI tests. Commands below use PowerShell from the repository root.

```powershell
.\backend\gradlew.bat -p backend clean build
node --test backend/src/test/js/ui-connection.test.cjs
```

Without the optional tools below, browser/media integration tests explicitly skip.
On Unix, use `./backend/gradlew -p backend ...`; portable tests do not imply Linux
desktop support. `build` also assembles and verifies the pilot JAR; there is no
Spring Boot application entry point to run with `bootRun`.

Gradle configuration caching is disabled in `backend/gradle.properties` because
the current pilot packaging tasks do not support it. No extra command-line flag
is needed; dependency downloads and ordinary up-to-date task checks still work.

## Set up the Windows pilot

1. Install or update **Google Chrome Stable** from [Google](https://www.google.com/chrome/)
   or **Microsoft Edge Stable** from [Microsoft](https://www.microsoft.com/edge/download).
   Playwright Java **1.64.0** uses the matching `chrome` or `msedge` channel; no browser-cache
   download or custom executable path is needed. Browsers update independently of StreamBridge.
   Startup checks the explicitly selected browser, or an available browser for the default-browser option.
   Discovery then uses the browser of the UI tab that starts that operation.

2. Obtain FFmpeg and FFprobe from a trusted distribution linked by the
   [FFmpeg project](https://ffmpeg.org/download.html). Review its license and verify
   its download checksum. Point to the directory containing both executables:

   ```powershell
   $env:STREAMBRIDGE_FFMPEG_DIR = 'C:/Tools/ffmpeg/bin' # replace with your directory
   ```

3. Start the launcher from this same terminal:

   ```powershell
   .\backend\gradlew.bat -p backend localUiLauncher
   ```

   This opens visible windows. The browser chosen for the UI is separate from the
   isolated Edge used for discovery. Use **Finish StreamBridge** in the launcher
   to stop the application; closing the UI tab does not stop a download.

For persistent source-launch settings, copy `scripts/launcher.example.json` to the
ignored `scripts/launcher.local.json`, edit the paths, and use `Start-StreamBridge.cmd`.
This respects PowerShell execution policy; do not bypass system policy to run it.

To run all Windows integration tests without visible windows:

```powershell
$env:STREAMBRIDGE_UI_BROWSER_CHECK = '1'
$env:STREAMBRIDGE_VISIBLE_BROWSER_CHECK = '0'
.\backend\gradlew.bat -p backend test --rerun-tasks
```

Keep the FFmpeg variable from setup; Edge must be installed. Fixtures use owned local
servers and generated media. No real video site is needed for these tests.

## Build an EXE application folder

Use Eclipse Temurin **21.0.13+9** in `JAVA_HOME`; packaging rejects a different
runtime build so an older local JDK cannot silently enter the package. Obtain it
from the [official release](https://github.com/adoptium/temurin21-binaries/releases/tag/jdk-21.0.13%2B9).
The Windows x64 HotSpot ZIP SHA-256 is
`a4dbaa05fca4bd89d84584e58c459bd732efebb1722af80ab13c6516832004f9`.

```powershell
.\backend\gradlew.bat -p backend packageWindowsApp
```

The new folder is under `backend/build/windows-app/<build-id>/StreamBridge`;
`backend/build/windows-app/latest-path.txt` gives its full path. Run
`StreamBridge.exe` and keep the entire folder together. Java is included;
Google Chrome or Microsoft Edge, and FFmpeg/FFprobe are external prerequisites. For persistent tool paths, copy
`backend/packaging/tools.example.properties` to
`%LOCALAPPDATA%/StreamBridge/pilot-launcher/tools.properties` and edit it.
Explicit environment variables take precedence. This is an unsigned developer
app-image, **not the self-contained alpha installer**. Its default numeric Windows
version is `0.1.0`; Gradle's development version is `0.1.0-SNAPSHOT`. The
[alpha.2 packaging profile](docs/alpha-release.md) selects `0.1.0-alpha.2` for the
JAR/release and `0.1.1` for both the Windows app-image and installer.

A separate [private installer workflow](docs/private-installer.md) bundles Java
and the owned FFmpeg runtime in a per-user EXE installer. **Installed Chrome or Edge Stable
is the only browser prerequisite.** Discovery uses a temporary profile, never
the user's normal browser profile. A missing selected browser or a failed protected launch produces
an error; there is no fallback download or launch without the sandbox.

Each release verifies its embedded payload and extracted application startup.
Reuse installation evidence when the installation contract is unchanged; see the
[release acceptance boundary](docs/alpha-release.md#exact-artifact-acceptance-before-publication).

The [alpha candidate packaging procedure](docs/alpha-release.md) prepares the
public installation identity and companion source/material files locally. It does
not publish a release; final artifact acceptance and publication remain separate.

Hidden package diagnostic (use an absolute path for the report):

```powershell
& '<application-folder>/StreamBridge.exe' '--self-check=C:/Temp/streambridge-check.json'
```

The report contains local paths; inspect it before sharing. Settings live under
`%LOCALAPPDATA%/StreamBridge`, working files under its `jobs` folder, and startup
logs under `pilot-launcher/startup-logs`. Source builds do not automatically
replace an existing installed application.

## Troubleshooting

- **Disconnected UI / 403:** open it from the launcher or copy the entire launch
  URL including its fragment. It contains a session key; do not share that URL.
- **No sources:** start playback in the discovery window, try the intended player,
  and check the activity message. Unsupported/compressed manifests may be skipped.
- **Tool startup failure:** inspect the diagnostic directory shown by the launcher.
  Check configured paths and reinstall the required tool version if needed.
  Do not disable the browser sandbox or certificate checks.
- **Failure report:** prefer the UI's technical report and remove any personal
  information before sharing. Raw startup logs are not a safe public attachment.

## Code and checks

Java 21, Playwright, Apache HttpClient 5, FFmpeg/FFprobe and plain HTML/CSS/JavaScript.
The runtime uses the JDK HTTP server, not Spring MVC. Spring Boot currently
provides build/dependency/test scaffolding. See [architecture](docs/architecture.md)
for the actual runtime, experimental source layout and future boundaries.

CI defines portable Java/UI checks, Windows hidden-browser/media integration,
Windows packaging/self-check, and a redacted secret scan. These workflows do not
publish an application or release. See [CONTRIBUTING.md](CONTRIBUTING.md).

## Authorship and license

Created and maintained by **Vladyslav Ponomarenko**, GitHub
[Nanachi357](https://github.com/Nanachi357), with AI-assisted development and
independent review of selected security scenarios. These reviews are not a full
security certification.

Project code is under the [MIT license](LICENSE). Third-party components retain
their own licenses and attribution; see [third-party notes](docs/third-party.md).
