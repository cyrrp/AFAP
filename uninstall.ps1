param([string]$GameDir = "$PSScriptRoot\..\..", [switch]$All, [string]$Target)
$ErrorActionPreference = 'Stop'
& "$PSScriptRoot\install.ps1" @PSBoundParameters -Uninstall
