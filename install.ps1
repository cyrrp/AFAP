param([string]$GameDir = "$PSScriptRoot\..\..", [switch]$Uninstall, [switch]$All, [string]$Target, [string]$ModDir)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath $GameDir).Path
$modRoot = if ($ModDir) { (Resolve-Path -LiteralPath $ModDir).Path }
    elseif ((Resolve-Path -LiteralPath "$PSScriptRoot\..\..").Path -eq $root) { (Resolve-Path -LiteralPath $PSScriptRoot).Path }
    else { Join-Path $root 'mods\AFAP' }
$modFolder = Split-Path -Leaf $modRoot
$mods = Join-Path $root 'mods'
if ((Split-Path -Parent $modRoot) -ne $mods) {
    throw "Extract AFAP directly under the game's mods folder (mods\AFAP\AFAP.bat). Found $modRoot."
}
$jar = Join-Path $modRoot 'agent\AFAPAgent.jar'
if (!(Test-Path -LiteralPath $jar -PathType Leaf)) { throw "Missing AFAP agent: $jar. Build or install the JAR first." }
function Format-AfapCopy([string]$dir) {
    $name = 'mods\' + [IO.Path]::GetFileName($dir)
    $info = Join-Path $dir 'mod_info.json'
    if ([IO.File]::Exists($info)) {
        try {
            $version = ([IO.File]::ReadAllText($info) | ConvertFrom-Json).version
            if ($version) { return "$name (v$version)" }
        } catch { } # A repack may have edited the metadata. The JAR still counts.
    }
    return $name
}
if (!$Uninstall) {
    Write-Host "Selected AFAP folder: $(Format-AfapCopy $modRoot)"
    $duplicates = $false
    foreach ($dir in [IO.Directory]::EnumerateDirectories($mods)) {
        if ($dir -ne $modRoot -and [IO.File]::Exists([IO.Path]::Combine($dir,'agent','AFAPAgent.jar'))) {
            Write-Warning "Another AFAP copy found: $(Format-AfapCopy $dir)"
            $duplicates = $true
        }
    }
    if ($duplicates) { Write-Warning 'Move unused copies outside mods. Do not run Uninstall from an old copy after switching.' }
}
$agentArg = "-javaagent:../mods/$modFolder/agent/AFAPAgent.jar"
$afapPattern = '^-javaagent:(?:.*?[/\\])?AFAPAgent\.jar(=.*)?$'
$depth = '-Djdk.xml.maxElementDepth=0'
$legacyDepth = '-Djdk.xml.maxElementDepth=256'
# Round-trip every original byte, including BOM, comments and non-ASCII paths.
$encoding = [Text.Encoding]::GetEncoding(28591)
if (!$Uninstall -and $encoding.GetString($encoding.GetBytes($modFolder)) -cne $modFolder) {
    throw "Cannot write this folder name without losing characters. Rename the AFAP folder to mods\AFAP and try again."
}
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

function Edit-AfapOptions([string]$text, [string]$path, [bool]$remove, [string]$options = '') {
    $newline = if ($text.Contains("`r`n")) { "`r`n" } else { "`n" }
    $line = [IO.Path]::GetFileName($path) -ne 'vmparams' -and $text.Contains($newline)
    $separator = if ($line) { $newline } else { ' ' }
    # Match whole arguments, keeping the original quote boundaries for edits.
    $first = $fr = $map = $pp = $cp = $xml = $xmlConfig = $legacy = $null
    $afap = @()
    $active = $text -replace '^\xEF\xBB\xBF', '   '
    foreach ($token in [regex]::Matches($active, '#[^\r\n]*|(?:[^\s"#]+|"[^"\r\n]*")+')) {
        $arg = $token.Value.Replace('"', '')
        if (!$arg.StartsWith('-')) { continue }
        if (!$first) { $first = $token }
        if ($arg -match $afapPattern) {
            $afap += $token
            if (!$remove -and $Matches[1]) {
                if ($options -and $options -cne $Matches[1]) {
                    throw "Conflicting AFAP options in $path. Keep one AFAPAgent.jar entry and retry."
                }
                $options = $Matches[1]
            }
        }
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
    if (!$All -and !$Target -and !$fr -and [IO.Path]::GetFileName($path) -ne 'fr.vmparams') { return $null }
    $installed = $afap[0]
    # Work backwards so offsets stay valid. Reparse after edits before touching XML or other agents.
    if ($afap.Count -gt 1) {
        Write-Host "Removing duplicate AFAP entries in $path"
        for ($i = $afap.Count - 1; $i -gt 0; $i--) { $text = Remove-AfapOption $text $afap[$i] }
        return Edit-AfapOptions $text $path $remove $options
    }
    if ($remove) {
        if (!$installed) { return $text }
        $backups = Get-ChildItem -LiteralPath (Split-Path $path) -Filter "$([IO.Path]::GetFileName($path)).afap-install-*" |
            Sort-Object Name -Descending
        $old = $null
        foreach ($backup in $backups) {
            $prior = $encoding.GetString([IO.File]::ReadAllBytes($backup.FullName))
            if ($null -eq $old) { $old = $prior }
            # Switching folders creates an intermediate backup pointing to the previous JAR.
            if ($prior -match 'AFAPAgent\.jar') { continue }
            if ((Edit-AfapOptions $prior $path $false) -ceq $text) { return $prior }
            break
        }
        if ($null -ne $old) {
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
        return Edit-AfapOptions $text $path $false $options
    }
    $next = if ($map) { $map } else { $pp }
    if ($fr -and $next -and $fr.Index -gt $next.Index) { throw "Invalid FR agent order in $path" }
    $arg = $agentArg + $options
    $agent = if ($arg -match '[\s#]') { '"' + $arg + '"' } else { $arg }
    if ($installed) {
        if ($legacy) {
            # The old AFAP limit overrides Mikohime's XML file even when it comes first.
            if ($xmlConfig -or $xml) { $text = Remove-AfapOption $text $legacy }
            else { $text = $text.Remove($legacy.Index, $legacy.Length).Insert($legacy.Index, $depth) }
            return Edit-AfapOptions $text $path $false $options
        }
        if (($fr -and $installed.Index -lt $fr.Index) -or ($next -and $installed.Index -gt $next.Index)) {
            Write-Host "Repairing AFAP agent order in $path"
            return Edit-AfapOptions (Remove-AfapOption $text $installed) $path $false $options
        }
        if ($installed.Value.Replace('"', '').Replace('\','/') -ine $arg.Replace('\','/')) {
            Write-Host "Switching $([IO.Path]::GetFileName($path)) from $($installed.Value) to $agent"
            return $text.Remove($installed.Index, $installed.Length).Insert($installed.Index, $agent)
        }
        return $text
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
    $new = Edit-AfapOptions $old $path $Uninstall.IsPresent
    if ($null -eq $new) { continue }
    $seen++
    if (!$Uninstall -and [IO.Path]::GetFileName($path) -eq 'fr.vmparams') {
        # A separate Java install can use the same file via AFAP.bat launch.
        $release = Join-Path $root 'jre\release'
        if ([IO.File]::Exists($release) -and [IO.File]::ReadAllText($release) -match '(?m)^JAVA_VERSION="(\d+)') {
            $major = [int]$Matches[1]
            if ($major -lt 27) {
                Write-Warning "The bundled jre is Java $major. Launching fr.bat or fr.exe with it will fail. Use Miko_Rouge.bat or AFAP.bat option 3 with Java 27 or 28."
            }
        }
    }
    if ($new -ceq $old) { continue }
    $action = if ($Uninstall) { 'uninstall' } else { 'install' }
    $changes += [pscustomobject]@{ Path=$path; Text=$new; Backup="$path.afap-$action-$stamp"; Action=$action }
}
if ($changes.Count -eq 0) {
    if ($Uninstall) { Write-Host 'AFAP is not installed in any compatible launch file.' }
    elseif ($seen -eq 0) { throw "No compatible Faster Rendering launch file (fr.vmparams or Miko_Simple.txt with fr.jar) found under $root." }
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
