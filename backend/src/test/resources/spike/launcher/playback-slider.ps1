$menu = [System.Windows.Automation.PropertyCondition]::new(
    [System.Windows.Automation.AutomationElement]::ControlTypeProperty,
    [System.Windows.Automation.ControlType]::Menu)
function Test-PlayerMenu {
    if ($env:SB_FIXED_QUALITY -ne 'true') { return $false }
    $scope = [System.Windows.Automation.TreeWalker]::ControlViewWalker.GetParent($slider)
    $open = $scope.FindFirst([System.Windows.Automation.TreeScope]::Descendants, $menu)
    return $open -and !$open.Current.IsOffscreen
}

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
            # A manual menu must not consume any of the bounded rewind attempts.
            if (Test-PlayerMenu) { Start-Sleep -Milliseconds 180; continue }
            [Console]::WriteLine(([long]($r.Value * 1000)).ToString() + ' ' + $maximum)
            $line = [Console]::ReadLine()
            if ($null -eq $line) { exit }
            $goal = [long]$line
            $rewind = $goal -eq -1
            if ($rewind -or ($goal -gt 0 -and $goal -lt $maximum)) {
                # A transient automatic match must not close the player's quality menu.
                if (Test-PlayerMenu) { continue }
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
