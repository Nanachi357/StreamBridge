# Only the private Chrome instance created for this job. Never activate a window.
$ErrorActionPreference = 'Stop'
$processId = [int]$env:SB_WINDOW_PID
$duration = [long]$env:SB_DURATION_MS
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes,WindowsBase
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class PlaybackWindow {
    [DllImport("user32.dll")] public static extern IntPtr SetThreadDpiAwarenessContext(IntPtr context);
    delegate bool Visitor(IntPtr h, IntPtr unused);
    [DllImport("user32.dll")] static extern bool EnumWindows(Visitor callback, IntPtr data);
    [DllImport("user32.dll")] static extern int GetClassName(IntPtr h, System.Text.StringBuilder name, int capacity);
    public static IntPtr Find(int owner) {
        IntPtr window = IntPtr.Zero;
        EnumWindows(delegate(IntPtr h, IntPtr unused) {
            int pid;
            if (GetWindowThreadProcessId(h, out pid) != 0 && pid == owner && IsWindowVisible(h)) {
                var name = new System.Text.StringBuilder(64);
                GetClassName(h, name, 64);
                if (name.ToString() == "Chrome_WidgetWin_1") {
                    if (window != IntPtr.Zero) { window = IntPtr.Zero; return false; }
                    window = h;
                }
            }
            return true;
        }, IntPtr.Zero);
        return window;
    }
    [DllImport("user32.dll")] static extern bool ScreenToClient(IntPtr h, ref long xy);
    [DllImport("user32.dll")] static extern bool PostMessage(IntPtr h, uint msg, IntPtr w, IntPtr l);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr h, out int pid);
    [DllImport("user32.dll")] static extern bool IsIconic(IntPtr h);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr h);
    public static bool Send(IntPtr h, int owner, int x, int y, bool click) {
        long pt = ((long)y << 32) | (uint)x;
        int pid;
        if (!ScreenToClient(h, ref pt) || !IsWindowVisible(h) || IsIconic(h)) return false;
        x = (int)pt; y = (int)(pt >> 32);
        if (x < 1 || y < 100 || x > 32767 || y > 32767) return false;
        if (GetWindowThreadProcessId(h, out pid) == 0 || pid != owner) return false;
        IntPtr pos = (IntPtr)((y << 16) | x);
        if (!click) return PostMessage(h, 512, IntPtr.Zero, pos);
        return PostMessage(h, 512, IntPtr.Zero, pos) &&
               PostMessage(h, 513, (IntPtr)1, pos) &&
               PostMessage(h, 514, IntPtr.Zero, pos) &&
               PostMessage(h, 512, IntPtr.Zero, (IntPtr)(((y - 90) << 16) | x));
    }
}
"@
$null = [PlaybackWindow]::SetThreadDpiAwarenessContext([IntPtr](-4))
$chrome = Get-Process -Id $processId
$handle = [PlaybackWindow]::Find($processId)
$root = [System.Windows.Automation.AutomationElement]::FromHandle($handle)
if ($root.Current.ProcessId -ne $processId) { exit }
$filter = [System.Windows.Automation.PropertyCondition]::new(
    [System.Windows.Automation.AutomationElement]::ControlTypeProperty,
    [System.Windows.Automation.ControlType]::Slider)
$range = [System.Windows.Automation.RangeValuePattern]::Pattern
$menu = [System.Windows.Automation.PropertyCondition]::new(
    [System.Windows.Automation.AutomationElement]::ControlTypeProperty,
    [System.Windows.Automation.ControlType]::Menu)
$slider = $null
while (!$chrome.HasExited) {
    try {
        if (!$slider) {
            $found = @()
            foreach ($item in $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $filter)) {
                $pattern = $null
                if (!$item.TryGetCurrentPattern($range, [ref]$pattern)) { continue }
                $r = $pattern.Current
                if ($r.Minimum -eq 0 -and [math]::Abs($r.Maximum * 1000 - $duration) -lt 2000) { $found += $item }
            }
            if ($found.Count -eq 1) { $slider = $found[0] }
        }
        if ($slider) {
            $r = $slider.GetCurrentPattern($range).Current
            $maximum = [long]($r.Maximum * 1000)
            if ($r.Minimum -ne 0 -or [math]::Abs($maximum - $duration) -ge 2000) { $slider = $null; continue }
            [Console]::WriteLine(([long]($r.Value * 1000)).ToString() + ' ' + $maximum)
            $line = [Console]::ReadLine()
            if ($null -eq $line) { exit }
            $goal = [long]$line
            $rewind = $goal -eq -1
            if ($rewind -or ($goal -gt 0 -and $goal -lt $maximum)) {
                # A transient automatic match must not close the player's quality menu.
                if ($env:SB_FIXED_QUALITY -eq 'true') {
                    $open = $root.FindFirst([System.Windows.Automation.TreeScope]::Descendants, $menu)
                    if ($open -and !$open.Current.IsOffscreen) { continue }
                }
                $b = $slider.Current.BoundingRectangle
                $offset = if ($rewind) { 1 } else { [int][math]::Floor($b.Width * $goal / $maximum) }
                if ($b.Width -ge 300 -and $b.Width -le 4000 -and $b.Height -ge 1 -and $b.Height -le 100 -and
                    ($rewind -or $offset -ge 2) -and $offset -lt $b.Width - 1 -and $slider.Current.IsEnabled) {
                    $point = [System.Windows.Point]::new([int]$b.X + $offset, [int]($b.Y + $b.Height / 2))
                    # Some players hide the controls between responses. Hover only in
                    # this window, then require a fresh hit on this exact slider.
                    if (![PlaybackWindow]::Send($handle, $processId, $point.X, $point.Y, $false)) { continue }
                    $hit = [System.Windows.Automation.AutomationElement]::FromPoint($point)
                    if (!$slider.Equals($hit)) {
                        Start-Sleep -Milliseconds $(if ($rewind) { 150 } else { 60 })
                        $hit = [System.Windows.Automation.AutomationElement]::FromPoint($point)
                    }
                    if ($slider.Equals($hit) -and !$chrome.HasExited -and
                        [PlaybackWindow]::Send($handle, $processId, $point.X, $point.Y, $true)) {
                        if ($rewind) { [Console]::WriteLine('rewind') } else { [Console]::WriteLine('seek') }
                    }
                }
            }
        }
    } catch { $slider = $null }
    if ($slider) { Start-Sleep -Milliseconds 85 } else { Start-Sleep -Milliseconds 600 }
}
