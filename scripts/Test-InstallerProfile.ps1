$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
Add-Type -AssemblyName System.IO.Compression
$temp = Join-Path ([IO.Path]::GetTempPath()) ('streambridge-alpha-test-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path "$temp/lib" -Force | Out-Null
function Reject([scriptblock]$Action, [string]$Message) {
    $failed=$false
    try { & $Action } catch { if ($_.Exception.Message -notlike "*$Message*") { throw }; $failed=$true }
    if (!$failed) { throw "Expected rejection: $Message" }
}
try {
    $private = & "$PSScriptRoot/Get-InstallerProfile.ps1"
    $alpha = & "$PSScriptRoot/Get-InstallerProfile.ps1" -Profile AlphaCandidate
    if ($private.upgradeCode -ne 'e1ec4f1f-4d19-4e5a-9f5a-095ab053ba09' -or $private.directory -ne 'StreamBridge Private Alpha') { throw 'Private upgrade compatibility changed.' }
    if ($alpha.upgradeCode -eq $private.upgradeCode -or $alpha.directory -eq $private.directory) { throw 'Public/private collision.' }
    if ($alpha.upgradeCode -ne 'b546a5b2-8dc5-46da-8919-8a2276425785' -or $alpha.directory -ne 'StreamBridge App') { throw 'Public upgrade compatibility changed.' }
    if ($alpha.label -ne 'v0.1.0-alpha.2' -or $alpha.releaseVersion -ne '0.1.0-alpha.2' -or $alpha.version -ne '0.1.1' -or
        $alpha.asset -ne 'StreamBridge-0.1.0-alpha.2-windows-x64.exe' -or
        $alpha.javaMaterials -ne 'StreamBridge-0.1.0-alpha.2-java-materials.zip' -or
        $alpha.ffmpegMaterials -ne 'StreamBridge-0.1.0-alpha.2-ffmpeg-materials.zip') { throw 'Alpha release identity mismatch.' }
    if ($private.version -ne '0.1.0' -or $private.asset -ne 'StreamBridge-0.1.0.exe') { throw 'Private version changed.' }
    if ($alpha.directory -eq 'StreamBridge' -or $alpha.menu -ne 'StreamBridge') { throw 'Installation must be separate from user data, with a stable menu name.' }
    foreach ($profile in @($private,$alpha)) {
        $identity = '<Wix xmlns="http://schemas.microsoft.com/wix/2006/wi"><Product Version="'+$profile.version+'" Manufacturer="Vladyslav Ponomarenko" UpgradeCode="'+$profile.upgradeCode+'"><Package InstallPrivileges="limited"/><Directory Id="LocalAppDataFolder"><Directory Id="INSTALLDIR" Name="'+$profile.directory+'"/></Directory></Product></Wix>'
        $check = @{InstallDirectory=$profile.directory; ExpectedUpgradeCode=$profile.upgradeCode; ExpectedVersion=$profile.version}
        & "$PSScriptRoot/Assert-InstallerIdentity.ps1" -Document ([xml]$identity) @check
        Reject { & "$PSScriptRoot/Assert-InstallerIdentity.ps1" -Document ([xml]$identity.Replace('Version="'+$profile.version+'"','Version="9.9.9"')) @check } 'product identity'
        Reject { & "$PSScriptRoot/Assert-InstallerIdentity.ps1" -Document ([xml]$identity.Replace('limited','elevated')) @check } 'elevated privileges'
        Reject { & "$PSScriptRoot/Assert-InstallerIdentity.ps1" -Document ([xml]$identity.Replace('LocalAppDataFolder','ProgramFilesFolder')) @check } 'installation directory'
        Reject { & "$PSScriptRoot/Assert-InstallerIdentity.ps1" -Document ([xml]$identity.Replace($profile.upgradeCode,'00000000-0000-0000-0000-000000000000')) @check } 'upgrade identity'
        Reject { & "$PSScriptRoot/Assert-InstallerIdentity.ps1" -Document ([xml]$identity.Replace('Vladyslav Ponomarenko','Other vendor')) @check } 'product identity'
    }
    # A renamed alpha.1 payload must not pass alpha.2 identity verification.
    Reject { & "$PSScriptRoot/Assert-InstallerIdentity.ps1" -Document ([xml]$identity.Replace('Version="0.1.1"','Version="0.1.0"')) @check } 'product identity'
    $repo=Split-Path -Parent $PSScriptRoot
    $notes=[IO.File]::ReadAllText("$repo/docs/releases/$($alpha.label).md")
    foreach($asset in @($alpha.asset,$alpha.javaMaterials,$alpha.ffmpegMaterials)) {
        if (!$notes.Contains($asset)) { throw "Release note asset mismatch: $asset" }
    }
    if (!$notes.Contains("https://github.com/Nanachi357/StreamBridge/releases/download/$($alpha.label)/$($alpha.asset)")) { throw 'Release download link mismatch.' }
    foreach($name in @('ALPHA-INSTALLER.txt','THIRD-PARTY.txt')) {
        $notice=[IO.File]::ReadAllText("$repo/backend/packaging/$name")
        if (!$notice.Contains("https://github.com/Nanachi357/StreamBridge/releases/tag/$($alpha.label)")) { throw "Material link mismatch: $name" }
    }
    # A synthetic JAR with hostile archive paths must preserve notice bytes without
    # allowing its entry paths to become disk paths or extracting executable code.
    $zip = [IO.Compression.ZipFile]::Open("$temp/lib/example.jar",[IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($name in @('../../LICENSE','native/NOTICE','native/evil.dll')) {
            $entry=$zip.CreateEntry($name)
            $writer=[IO.StreamWriter]::new($entry.Open())
            try { $writer.Write('original notice bytes') } finally { $writer.Dispose() }
        }
    } finally { $zip.Dispose() }
    @{files=@(@{path='example.jar'; bytes=(Get-Item -LiteralPath "$temp/lib/example.jar").Length; sha256=(Get-FileHash -LiteralPath "$temp/lib/example.jar").Hash})} | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath "$temp/libraries.json"
    & "$PSScriptRoot/Export-JarNotices.ps1" -LibraryDirectory "$temp/lib" -Destination "$temp/notices" -LibraryManifest "$temp/libraries.json"
    $index=Get-Content -LiteralPath "$temp/notices/index.json" -Raw | ConvertFrom-Json
    if ($index.libraries.Count -ne 1 -or $index.libraries[0].notices.Count -ne 2) { throw 'Notice selection mismatch.' }
    foreach ($notice in $index.libraries[0].notices) {
        if ([IO.File]::ReadAllText((Join-Path "$temp/notices" $notice.file)) -ne 'original notice bytes') { throw 'Notice bytes altered.' }
    }
    if (Test-Path -LiteralPath "$temp/LICENSE") { throw 'Notice path escaped.' }
    Reject { & "$PSScriptRoot/Export-JarNotices.ps1" -LibraryDirectory "$temp/lib" -Destination "$temp/notices" -LibraryManifest "$temp/libraries.json" } 'fresh notice'
    [IO.File]::WriteAllText("$temp/lib/example.jar",'changed artifact')
    Reject { & "$PSScriptRoot/Export-JarNotices.ps1" -LibraryDirectory "$temp/lib" -Destination "$temp/changed-notices" -LibraryManifest "$temp/libraries.json" } 'File differs'
    Write-Output 'PASS: alpha.2/private identities, 11 invalid identity cases, release links, notice bytes, archive-path isolation and overwrite protection.'
} finally {
    $resolved=[IO.Path]::GetFullPath($temp)
    $parent=[IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\','/') + [IO.Path]::DirectorySeparatorChar
    if (!$resolved.StartsWith($parent,[StringComparison]::OrdinalIgnoreCase) -or (Split-Path -Leaf $resolved) -notlike 'streambridge-alpha-test-*') { throw 'Unsafe test cleanup.' }
    Remove-Item -LiteralPath $resolved -Recurse -Force
}
