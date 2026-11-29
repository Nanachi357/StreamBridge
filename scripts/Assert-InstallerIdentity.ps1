param(
    [Parameter(Mandatory)][xml]$Document,
    [Parameter(Mandatory)][string]$InstallDirectory,
    [Parameter(Mandatory)][string]$ExpectedVersion,
    [string]$ExpectedUpgradeCode = ''
)
$ErrorActionPreference = 'Stop'
# Shared by the extracted-payload check and synthetic version/scope regressions.
$ns = [Xml.XmlNamespaceManager]::new($Document.NameTable)
$ns.AddNamespace('w','http://schemas.microsoft.com/wix/2006/wi')
$package = $Document.SelectSingleNode('/w:Wix/w:Product/w:Package',$ns)
if ($null -eq $package -or $package.InstallPrivileges -ne 'limited') { throw 'Installer requires elevated privileges.' }
$install = $Document.SelectSingleNode('//w:Directory[@Id="INSTALLDIR"]',$ns)
if ($null -eq $install -or $install.ParentNode.Id -ne 'LocalAppDataFolder' -or $install.Name -ne $InstallDirectory) { throw 'Unexpected installation directory.' }
$product = $Document.SelectSingleNode('/w:Wix/w:Product',$ns)
if ($ExpectedUpgradeCode -and [guid]$product.UpgradeCode -ne [guid]$ExpectedUpgradeCode) { throw 'Unexpected upgrade identity.' }
if ($product.Version -ne $ExpectedVersion -or $product.Manufacturer -ne 'Vladyslav Ponomarenko') { throw 'Unexpected product identity.' }
