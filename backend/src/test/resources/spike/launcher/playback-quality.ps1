# One attempt in the same player group. Do not click arbitrary text or guess among matches.
$want = [int]$env:SB_QUALITY
if ($want -notin 720,1080) { exit 1 }
$types = [System.Windows.Automation.ControlType]
$tree = [System.Windows.Automation.TreeScope]::Descendants
$walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker
$label = '^(Quality|Якість|Качество|Qualität|Calidad|Qualité)(?:\s+|:\s*|$)'
$settings = '^(Settings|Налаштування|Настройки|Параметри|Einstellungen|Configuración|Paramètres)$'
function Test-Resolution($name) {
    return $name.Trim() -match ('^' + $want + '[pр](?:24|25|30|48|50|60|90|120)?(?:\s+(?:HD|FHD|Full HD))?$')
}

function Find-Controls($parent, $type, $pattern) {
    $rule = [System.Windows.Automation.PropertyCondition]::new(
        [System.Windows.Automation.AutomationElement]::ControlTypeProperty, $type)
    foreach ($item in $parent.FindAll($tree, $rule)) {
        if ($item.Current.Name.Trim() -match $pattern) { $item }
    }
}
function Test-Available($item) {
    $c = $item.Current
    $b = $c.BoundingRectangle
    return $c.IsEnabled -and !$c.IsOffscreen -and !$b.IsEmpty -and $b.Width -gt 4 -and $b.Height -gt 4
}
function Find-Menu {
    $menus = @(Find-Controls $player $types::Menu '.*')
    if ($menus.Count -ne 1 -or !(Test-Available $menus[0])) { exit 1 }
    return $menus[0]
}
function Confirm-Player {
    if ($chrome.HasExited -or [PlaybackWindow]::Find($processId) -ne $handle -or
        [PlaybackWindow]::UserInput($handle, $lastInput) -or !$walker.GetParent($slider).Equals($player)) { exit 1 }
    $r = $slider.GetCurrentPattern($range).Current
    if ($r.Minimum -ne 0 -or [math]::Abs($r.Maximum * 1000 - $duration) -ge 2000) { exit 1 }
}
function Try-Settings {
    Confirm-Player
    $b = $slider.Current.BoundingRectangle
    if (![PlaybackWindow]::Send($handle,$processId,[int]($b.X+$b.Width/2),[int]($b.Y-90),$false)) { exit 1 }
    Start-Sleep -Milliseconds 250
    $buttons = @(Find-Controls $player $types::Button $settings)
    if ($buttons.Count -gt 1) { exit 1 }
    if (!$buttons.Count -or !(Test-Available $buttons[0])) { return $false }
    $button = $buttons[0]
    $rect = $button.Current.BoundingRectangle
    $pt = [System.Windows.Point]::new([int]($rect.X+$rect.Width/2),[int]($rect.Y+$rect.Height/2))
    if ($pt.X -lt $b.Left -or $pt.X -gt $b.Right -or [math]::Abs($pt.Y-$b.Y) -gt 130) { exit 1 }
    if (![PlaybackWindow]::Send($handle,$processId,$pt.X,$pt.Y,$false)) { exit 1 }
    Start-Sleep -Milliseconds 120
    $hit = [System.Windows.Automation.AutomationElement]::FromPoint($pt)
    for ($i=0; $i -lt 4 -and $hit; $i++) {
        if ($hit.Equals($button)) {
            Confirm-Player
            if ($button.Current.Name.Trim() -notmatch $settings -or
                ![PlaybackWindow]::Send($handle,$processId,$pt.X,$pt.Y,$true)) { exit 1 }
            Start-Sleep -Milliseconds 850
            return $true
        }
        $hit = $walker.GetParent($hit)
    }
    return $false
}
function Switch-SettingsMenu {
    # A layout shift can move the button between hover and hit test. Never retry a click.
    for ($trial=0; $trial -lt 3; $trial++) {
        if (Try-Settings) { return }
        Start-Sleep -Milliseconds 350
    }
    exit 1
}
# Include offscreen and disabled matches when checking for ambiguity, but never select them.
function Find-Resolution($options) {
    $targets = @($options | Where-Object { Test-Resolution $_.Current.Name })
    if ($options.Count -lt 2 -or $targets.Count -ne 1 -or !(Test-Available $targets[0])) { return }
    return $targets[0]
}
function Get-QualityItem {
    $items = @(Find-Controls (Find-Menu) $types::MenuItem $label)
    if ($items.Count -ne 1) { exit 1 }
    return $items[0]
}

$timer = [Diagnostics.Stopwatch]::StartNew()
$lastInput = [PlaybackWindow]::InputTime()
Start-Sleep -Milliseconds 2700
do {
    $bars = @(foreach ($item in $root.FindAll($tree,$filter)) {
        $pattern = $null
        if (!$item.TryGetCurrentPattern($range,[ref]$pattern)) { continue }
        $r = $pattern.Current
        if ($r.Minimum -eq 0 -and [math]::Abs($r.Maximum * 1000 - $duration) -lt 2000 -and
            $item.Current.BoundingRectangle.Width -ge 300) { $item }
    })
    if ($bars.Count -gt 1) { exit 1 }
    if ($bars.Count -eq 1) { break }
    Start-Sleep -Milliseconds 350
} while (!$chrome.HasExited -and $timer.Elapsed.TotalSeconds -lt 7)
if ($bars.Count -ne 1) { exit 1 }
$slider = $bars[0]
$player = $walker.GetParent($slider)
if ($player.Current.ControlType -ne $types::Group) { exit 1 }
$ancestor = $player
for ($i=0; $i -lt 20 -and $ancestor; $i++) {
    if ($ancestor.Current.ControlType -eq $types::Document) { break }
    $ancestor = $walker.GetParent($ancestor)
}
if (!$ancestor -or $ancestor.Current.ControlType -ne $types::Document) { exit 1 }
if (@(Find-Controls $player $types::Menu '.*').Count) { exit 1 }
Switch-SettingsMenu
$quality = Get-QualityItem
Confirm-Player
if ($quality.Current.IsOffscreen) {
    $quality.GetCurrentPattern([System.Windows.Automation.ScrollItemPattern]::Pattern).ScrollIntoView()
    Start-Sleep -Milliseconds 350
}
if (!(Test-Available $quality)) { exit 1 }
Confirm-Player
$expand = $null
if ($quality.TryGetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern,[ref]$expand)) {
    $expand.Expand()
} else {
    $quality.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
}
Start-Sleep -Milliseconds 820
$menu = Find-Menu
$options = @(Find-Controls $menu $types::RadioButton '^\d{3,4}[pр]'
             Find-Controls $menu $types::MenuItem '^\d{3,4}[pр]')
$target = Find-Resolution $options
if (!$target) { exit 1 }
$selection = $target.GetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern)
Confirm-Player
if (!$menu.Equals((Find-Menu)) -or !(Test-Resolution $target.Current.Name)) { exit 1 }
$selection.Select()
Start-Sleep -Milliseconds 400
# An adaptive match is not a fixed selection. Read the setting back before reporting success.
if (@(Find-Controls $player $types::Menu '.*').Count) { exit 1 }
Switch-SettingsMenu
# Read only the newly opened menu. The player can rebuild it while switching.
$confirmed = $false
for ($read=0; $read -lt 6; $read++) {
    Confirm-Player
    $menus = @(Find-Controls $player $types::Menu '.*')
    if ($menus.Count -gt 1) { exit 1 }
    if ($menus.Count -eq 1) {
        $items = @(Find-Controls $menus[0] $types::MenuItem $label)
        if ($items.Count -gt 1) { exit 1 }
        if ($items.Count -eq 1 -and (Test-Resolution ($items[0].Current.Name.Trim() -replace $label,''))) {
            $confirmed = $true
            break
        }
    }
    Start-Sleep -Milliseconds 300
}
if ($menus.Count -eq 1 -and $menus[0].Equals((Find-Menu))) { Switch-SettingsMenu }
if ($confirmed) { exit 17 }
exit 1
