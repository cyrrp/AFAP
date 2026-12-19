param([string]$GameDir = "$PSScriptRoot\..\..", [switch]$All, [string]$Target, [string]$ModDir)
$ErrorActionPreference = 'Stop'
& "$PSScriptRoot\install.ps1" @PSBoundParameters -Uninstall
