param([string]$GameDir = "$PSScriptRoot\..\..", [switch]$Uninstall, [switch]$All, [string]$Target, [string]$ModDir)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath $GameDir).Path
$modRoot = if ($ModDir) { (Resolve-Path -LiteralPath $ModDir).Path }
    elseif ((Resolve-Path -LiteralPath "$PSScriptRoot\..\..").Path -eq $root) { (Resolve-Path -LiteralPath $PSScriptRoot).Path }
    else { Join-Path $root 'mods\AFAP' }
$modFolder = Split-Path -Leaf $modRoot
$jar = Join-Path $modRoot 'agent\AFAPAgent.jar'
if (!(Test-Path -LiteralPath $jar -PathType Leaf)) { throw "Missing AFAP agent: $jar. Build or install the JAR first." }
$agentArg = "-javaagent:../mods/$modFolder/agent/AFAPAgent.jar"
$agent = if ($agentArg -match '\s') { "`"$agentArg`"" } else { $agentArg }
$afapPattern = '^-javaagent:(?:.*[/\\])?AFAPAgent\.jar(?:=|$)'
$depth = '-Djdk.xml.maxElementDepth=0'
$legacyDepth = '-Djdk.xml.maxElementDepth=256'
# Round-trip every original byte, including BOM, comments and non-ASCII paths.
$encoding = [Text.Encoding]::GetEncoding(28591)
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fffffff'
$maxBackups = 3
$files = 'starsector-core\fr.vmparams','vmparams','Miko_Simple.txt','starsector-core\vmparams','starsector-core\Miko_Simple.txt'
if ($Target) {
    $Target = $Target.Replace('/', '\')
    $files = $files | Where-Object { $_ -eq $Target -or (Join-Path $root $_) -eq $Target }
    if (!$files) { throw "Unknown launch configuration: $Target" }
}

function Remove-AfapOption([string]$text, $token) {
    $end = $token.Index + $token.Length
    $space = [regex]::Match($text.Substring($end), '^(?:\r?\n|[ \t])')
    return $text.Remove($token.Index, $token.Length + $space.Length)
}

function Edit-AfapOptions([string]$text, [string]$path, [bool]$remove) {
    $newline = if ($text.Contains("`r`n")) { "`r`n" } else { "`n" }
    $line = [IO.Path]::GetFileName($path) -ne 'vmparams' -and $text.Contains($newline)
    $separator = if ($line) { $newline } else { ' ' }
    # Match whole arguments, keeping the original quote boundaries for edits.
    $first = $fr = $map = $pp = $cp = $installed = $xml = $xmlConfig = $legacy = $null
    $active = $text -replace '^\xEF\xBB\xBF', '   '
    foreach ($token in [regex]::Matches($active, '#[^\r\n]*|(?:[^\s"#]+|"[^"\r\n]*")+')) {
        $arg = $token.Value.Replace('"', '')
        if (!$arg.StartsWith('-')) { continue }
        if (!$first) { $first = $token }
        if ($arg -match $afapPattern) { $installed = $token }
        elseif ($arg -match '^-Djdk\.xml\.maxElementDepth=') {
            if ($arg -eq $legacyDepth) { $legacy = $token }
            else { $xml = $token }
        }
        elseif ($arg -match '^-Djava\.xml\.config\.file=') { $xmlConfig = $token }
        elseif ($arg -match '^-(?:classpath|cp|-class-path)$') { $cp = $token }
        elseif ($arg -match '^-javaagent:(?:.*[/\\])?fr\.jar(?:=|$)') { $fr = $token }
        elseif ($arg -match '^-javaagent:(?:.*[/\\])?StarsectorMapTelemetryAgent\.jar(?:=|$)') { $map = $token }
        elseif ($arg -match '^-javaagent:(?:.*[/\\])?StarsectorPrepatcherAgent\.jar(?:=|$)') { $pp = $token }
    }
    if (!$All -and !$Target -and !$fr -and [IO.Path]::GetFileName($path) -ne 'fr.vmparams') { return $text }
    if ($remove) {
        if (!$installed) { return $text }
        $original = Get-ChildItem -LiteralPath (Split-Path $path) -Filter "$([IO.Path]::GetFileName($path)).afap-install-*" |
            Sort-Object Name -Descending | Select-Object -First 1
        if ($original) {
            $old = $encoding.GetString([IO.File]::ReadAllBytes($original.FullName))
            # Restore the exact input unless the player has since edited it.
            if ($old -notmatch 'AFAPAgent\.jar' -and (Edit-AfapOptions $old $path $false) -ceq $text) { return $old }
            $upgraded = $old -match 'AFAPAgent\.jar' -and $old.Contains($legacyDepth)
            if ($xml -and $xml.Value.Replace('"', '') -eq $depth -and
                    ($upgraded -or $old -notmatch '-Djdk\.xml\.maxElementDepth=')) {
                if ($xml.Index -lt $installed.Index) { return Remove-AfapOption (Remove-AfapOption $text $installed) $xml }
                $text = Remove-AfapOption $text $xml
            }
        }
        return Remove-AfapOption $text $installed
    }
    # Prepatcher validates that it is the last agent, including in generated Miko files.
    if ($map -and $pp -and $map.Index -gt $pp.Index) {
        $text = $text.Remove($map.Index, $map.Length).Insert($map.Index, $pp.Value)
        $text = $text.Remove($pp.Index, $pp.Length).Insert($pp.Index, $map.Value)
        return Edit-AfapOptions $text $path $false
    }
    $next = if ($map) { $map } else { $pp }
    if ($fr -and $next -and $fr.Index -gt $next.Index) { throw "Invalid FR agent order in $path" }
    if ($installed) {
        if (!$legacy) { return $text }
        # The old AFAP limit overrides Mikohime's XML file even when it comes first.
        if ($xmlConfig -or $xml) { return Remove-AfapOption $text $legacy }
        return $text.Remove($legacy.Index, $legacy.Length).Insert($legacy.Index, $depth)
    }
    $tokens = @($agent)
    # A system property would override the XML limits supplied by Mikohime.
    if (!$xml -and !$legacy -and !$xmlConfig) { $tokens += $depth }
    $block = $tokens -join $separator
    if ($fr) { return $text.Insert($fr.Index + $fr.Length, $separator + $block) }
    if (!$first) { throw "No JVM options found in $path" }
    if (!$next) { $next = if ($cp) { $cp } else { $first } }
    return $text.Insert($next.Index, $block + $separator)
}

$changes = @()
$seen = 0
foreach ($relative in $files) {
    $path = Join-Path $root $relative
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) { continue }
    $old = $encoding.GetString([IO.File]::ReadAllBytes($path))
    if ($All -or $Target -or [IO.Path]::GetFileName($path) -eq 'fr.vmparams' -or $old -match '-javaagent:(?:.*[/\\])?fr\.jar(?:=|\s|"|$)') { $seen++ }
    $new = Edit-AfapOptions $old $path $Uninstall.IsPresent
    if ($new -ceq $old) { continue }
    $action = if ($Uninstall) { 'uninstall' } else { 'install' }
    $changes += [pscustomobject]@{ Path=$path; Text=$new; Backup="$path.afap-$action-$stamp"; Action=$action }
}
if ($changes.Count -eq 0) {
    if ($Uninstall) { Write-Host 'AFAP is not installed in any compatible launch file.' }
    elseif ($seen -eq 0) { Write-Host "No compatible Faster Rendering launch file (fr.vmparams or Miko_Simple.txt with fr.jar) found under $root." }
    else { Write-Host 'AFAP is already installed.' }
    exit 0
}
function Prune-AfapBackups([string]$path, [string]$action, [int]$keep) {
    $backups = @(Get-ChildItem -LiteralPath (Split-Path $path) -Filter "$([IO.Path]::GetFileName($path)).afap-$action-*" |
        Sort-Object Name -Descending)
    if ($backups.Count -le 1) { return }
    $seenHashes = [System.Collections.Generic.HashSet[string]]::new()
    $kept = 0
    foreach ($file in $backups) {
        $hash = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash
        if ($kept -lt $keep -and $seenHashes.Add($hash)) {
            $kept++
        } else {
            Remove-Item -LiteralPath $file.FullName -Force -ErrorAction SilentlyContinue
        }
    }
}
$edited = @()
$created = @()
try {
    foreach ($change in $changes) {
        [IO.File]::Copy($change.Path, $change.Backup)
        $created += $change.Backup
        [IO.File]::WriteAllBytes($change.Path, $encoding.GetBytes($change.Text))
        $edited += $change
        Write-Host "Updated $($change.Path)"
    }
} catch {
    foreach ($change in $edited) { [IO.File]::Copy($change.Backup, $change.Path, $true) }
    foreach ($backup in $created) { Remove-Item -LiteralPath $backup -Force -ErrorAction SilentlyContinue }
    throw
}
foreach ($change in $edited) { Prune-AfapBackups $change.Path $change.Action $maxBackups }
