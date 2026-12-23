package dev.streambridge.spike;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PlaybackQualityTest {
    @Test void packagedMenuRulesHaveNoAmbiguousOrPaidFallback() throws Exception {
        String script = PlaybackWindow.resource("quality");
        if (!System.getProperty("os.name").startsWith("Windows")) return;
        // Parse the actual script but execute only its pure matching functions. No desktop access.
        String cases = """
                $ErrorActionPreference = 'Stop'
                $source = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($env:SB_RULES))
                $ast = [scriptblock]::Create($source).Ast
                $functions = $ast.FindAll({param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst]},$true)
                foreach ($f in $functions) {
                    if ($f.Name -in 'Test-Resolution','Test-Available','Find-Resolution') {
                        . ([scriptblock]::Create($f.Extent.Text))
                    }
                }
                function Option($name, $enabled=$true, $hidden=$false) {
                    @{Current=@{Name=$name; IsEnabled=$enabled; IsOffscreen=$hidden;
                        BoundingRectangle=@{Width=90; Height=32; IsEmpty=$false}}}
                }
                foreach ($want in 720,1080) {
                    $low = Option '360p'
                    $good = Option "$($want)p60 HD"
                    if ((Find-Resolution @($low,$good)).Current.Name -ne $good.Current.Name) {exit 2}
                    if (Find-Resolution @($good, (Option "$($want)p"))) {exit 3}
                    if (Find-Resolution @($low, (Option $good.Current.Name $false))) {exit 4}
                    if (Find-Resolution @($low, (Option $good.Current.Name $true $true))) {exit 5}
                    foreach ($name in "Auto ($($want)p)", "$($want)p Premium", "$($want)p60 HD upgrade",
                            "Buy $($want)p", "$($want)p600", '480p', '2160p') {
                        if (Find-Resolution @($low, (Option $name))) {exit 6}
                    }
                }
                exit 0
                """;
        var shell = Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        var builder = new ProcessBuilder(shell.toString(), "-NoProfile", "-NonInteractive", "-EncodedCommand",
                Base64.getEncoder().encodeToString(cases.getBytes(StandardCharsets.UTF_16LE))).redirectErrorStream(true);
        builder.environment().put("SB_RULES", Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8)));
        var worker = builder.start();
        try {
            assertTrue(worker.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, worker.exitValue(), () -> worker.inputReader().lines().limit(4).toList().toString());
        } finally {
            worker.destroyForcibly();
        }
    }
}
