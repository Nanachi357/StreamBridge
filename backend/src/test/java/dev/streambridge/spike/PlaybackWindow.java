package dev.streambridge.spike;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;

/** Run only packaged UI Automation scripts against the private browser process. */
final class PlaybackWindow {
    private PlaybackWindow() {}

    static String resource(String name) throws IOException {
        try (var input = PlaybackWindow.class.getResourceAsStream("/spike/launcher/playback-" + name + ".ps1")) {
            if (input == null) throw new IOException("PLAYBACK_CONTROL_UNAVAILABLE");
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static ProcessBuilder command(String operation, long pid, long duration) throws IOException {
        String script = resource("window") + "\n" + resource(operation);
        Path shell = Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        var builder = new ProcessBuilder(shell.toString(), "-NoProfile", "-NonInteractive", "-Command",
                "& ([scriptblock]::Create([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($env:SB_CONTROL))))");
        var env = builder.environment();
        env.put("SB_CONTROL", Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8)));
        env.put("SB_WINDOW_PID", Long.toString(pid));
        env.put("SB_DURATION_MS", Long.toString(duration));
        return builder;
    }
}
