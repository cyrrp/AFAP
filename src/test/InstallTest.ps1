$ErrorActionPreference = 'Stop'
$root = Join-Path $env:TEMP ("afap-options-" + [guid]::NewGuid())
$core = New-Item -ItemType Directory -Path "$root\starsector-core"
$install = "$PSScriptRoot\..\..\install.ps1"
$uninstall = "$PSScriptRoot\..\..\uninstall.ps1"
$fr = '-javaagent:fr.jar'
$map = '-javaagent:../mods/Map/agent/StarsectorMapTelemetryAgent.jar'
$pp = '-javaagent:../mods/StarsectorPrepatcher/agent/StarsectorPrepatcherAgent.jar'
$quotedFr = '"-javaagent:C:\Game Files\fr.jar=profile name"'
$quotedMap = '-javaagent:"../mods/Map Tools/StarsectorMapTelemetryAgent.jar"'
$quotedPp = '"-javaagent:../mods/Star Patcher/StarsectorPrepatcherAgent.jar"'
$vanilla = "java.exe -Xmx4g -cp game.jar Main # $fr"
$original = @{
    "$core\fr.vmparams" = @($fr,$map,$pp,'-classpath','fr.jar') -join [Environment]::NewLine
    "$root\vmparams" = "java.exe -Xmx4g $fr $pp -cp game.jar Main"
    "$root\Miko_Simple.txt" = @('-Djdk.xml.maxElementDepth=512',$quotedFr,$quotedPp,$quotedMap,'-classpath fr.jar') -join [Environment]::NewLine
    "$core\Miko_Simple.txt" = '-javaagent:"C:\Game Files\fr.jar" ' + $quotedPp
}
try {
    foreach ($path in $original.Keys) { [IO.File]::WriteAllText($path,$original[$path]) }
    [IO.File]::WriteAllText("$core\vmparams", $vanilla)
    foreach ($script in $install,$uninstall) {
        try { & $script $root; throw 'Missing JAR accepted' }
        catch { if ($_.Exception.Message -notlike '*AFAPAgent.jar*') { throw } }
    }
    if (Get-ChildItem $root -Recurse -Filter '*.afap-*') { throw 'Edited files before verifying JAR' }
    New-Item -ItemType File -Force "$root\mods\AFAP\agent\AFAPAgent.jar" | Out-Null
    & $install $root
    & $install $root
    if ([IO.File]::ReadAllText("$core\vmparams") -cne $vanilla -or (Get-ChildItem "$core\vmparams.afap-*")) {
        throw 'Edited vanilla vmparams'
    }
    $quoted = [IO.File]::ReadAllText("$root\Miko_Simple.txt")
    $expected = @($quotedFr,'-javaagent:../mods/AFAP/agent/AFAPAgent.jar',$quotedMap,$quotedPp) -join [Environment]::NewLine
    if (!$quoted.Contains($expected) -or
        ![IO.File]::ReadAllText("$core\Miko_Simple.txt").StartsWith('-javaagent:"C:\Game Files\fr.jar" -javaagent:../mods/AFAP/')) {
        throw 'Quoted agent path split or reordered incorrectly'
    }
    foreach ($path in $original.Keys) {
        $text = [IO.File]::ReadAllText($path)
        $depth = if ($original[$path].Contains('maxElementDepth=512')) { 512 } else { 0 }
        if (!$text.Contains("-Djdk.xml.maxElementDepth=$depth")) { throw "Wrong XML depth in $path" }
        if (($text -split 'AFAPAgent.jar').Length -ne 2 -or $text -notmatch 'AFAPAgent.jar[\s\S]+StarsectorPrepatcherAgent.jar' -or
            ($text.Contains($fr) -and $text.IndexOf($fr) -gt $text.IndexOf('AFAPAgent.jar')) -or
            ($text.Contains($map) -and $text.IndexOf($map) -lt $text.IndexOf('AFAPAgent.jar')) -or
            ($text.Contains($map) -and $text.IndexOf($map) -gt $text.IndexOf($pp)) -or
            ($text -split 'maxElementDepth').Length -ne 2) { throw "Bad agent order or duplicate flag in $text" }
    }
    & $uninstall $root
    foreach ($path in $original.Keys) {
        if ([IO.File]::ReadAllText($path) -cne $original[$path]) { throw "Rollback changed $path" }
        if (!(Get-ChildItem "$path.afap-install-*")) { throw "No backup for $path" }
    }
    & $install $root -Target 'starsector-core\vmparams'
    if ([IO.File]::ReadAllText("$core\vmparams") -notmatch 'AFAPAgent.jar' -or
        [IO.File]::ReadAllText("$root\vmparams") -cne $original["$root\vmparams"]) { throw 'Incorrect -Target selection' }
    & $uninstall $root -All
    if ([IO.File]::ReadAllText("$core\vmparams") -cne $vanilla) { throw 'Explicit uninstall failed' }
    $tagged = New-Item -ItemType Directory -Force "$root\mods\(OPTIMIZATION) AFAP\agent"
    New-Item -ItemType File -Force "$tagged\AFAPAgent.jar" | Out-Null
    & $install $root -ModDir "$root\mods\(OPTIMIZATION) AFAP"
    if ([IO.File]::ReadAllText("$core\fr.vmparams") -notmatch [regex]::Escape('"-javaagent:../mods/(OPTIMIZATION) AFAP/agent/AFAPAgent.jar"')) {
        throw 'Tagged folder path not quoted or installed'
    }
    & $uninstall $root -ModDir "$root\mods\(OPTIMIZATION) AFAP"
    if ([IO.File]::ReadAllText("$core\fr.vmparams") -cne $original["$core\fr.vmparams"]) { throw 'Tagged folder uninstall failed' }
    $locked = [IO.File]::Open("$root\vmparams", 'Open', 'Read', 'Read')
    try {
        $failed = $false
        try { & $install $root } catch { $failed = $true }
        if (!$failed -or [IO.File]::ReadAllText("$core\fr.vmparams") -cne $original["$core\fr.vmparams"]) {
            throw 'Partial installation after write failure'
        }
    } finally { $locked.Dispose() }
    $cache = '-javaagent:fr-resource-cache-agent.jar=gameRoot=.,installRoot=..,cacheDir=..\\fr-resource-cache,flushDelaySeconds=30,maxFileSize=1048576'
    $config = '-Djava.xml.config.file=..\\mikohime/miko_jxp.properties'
    foreach ($agents in @("$fr", "$cache`r`n$fr")) {
        $miko = "$root\Miko_Simple.txt"
        $inputText = "$config`r`n$agents`r`n`"$pp`"`r`n-classpath fr.jar;../mikohime/lwjgl.jar"
        [IO.File]::WriteAllText($miko, $inputText)
        & $install $root -Target Miko_Simple.txt
        & $install $root -Target Miko_Simple.txt
        if ([IO.File]::ReadAllText($miko) -cne $inputText.Replace($fr, "$fr`r`n-javaagent:../mods/AFAP/agent/AFAPAgent.jar")) {
            throw 'Mikohime agent chain or XML configuration changed'
        }
        & $uninstall $root -Target Miko_Simple.txt
        if ([IO.File]::ReadAllText($miko) -cne $inputText) { throw 'Mikohime rollback failed' }
    }
    $afap = '-javaagent:../mods/AFAP/agent/AFAPAgent.jar'
    $legacy = '-Djdk.xml.maxElementDepth=256'
    $zero = '-Djdk.xml.maxElementDepth=0'
    $chain = "$fr $afap $pp"
    foreach ($case in @(
        @{ old="$fr $afap $legacy $pp"; next="$fr $afap $zero $pp" },
        @{ old="$config $fr $afap $legacy $pp"; next="$config $chain" },
        @{ old="`"$legacy`"`r`n$chain`r`n$config"; next="$chain`r`n$config" },
        @{ old="$chain -Djdk.xml.maxElementDepth=512 # $legacy"; next="$chain -Djdk.xml.maxElementDepth=512 # $legacy" },
        @{ old="$chain $zero"; next="$chain $zero" }
    )) {
        [IO.File]::WriteAllText($miko, $case.old)
        & $install $root -Target Miko_Simple.txt
        & $install $root -Target Miko_Simple.txt
        if ([IO.File]::ReadAllText($miko) -cne $case.next) { throw "Broken XML upgrade from $($case.old)" }
    }
    # Verify backup deduplication and retention cap across repeated install/uninstall cycles.
    $prune = "$root\Miko_Simple.txt"
    Get-ChildItem -LiteralPath $root -Filter 'Miko_Simple.txt.afap-*' | Remove-Item -Force
    $baseMiko = "$config`r`n$fr`r`n$pp"
    [IO.File]::WriteAllText($prune, $baseMiko)
    for ($i = 0; $i -lt 5; $i++) {
        & $install $root -Target Miko_Simple.txt
        & $uninstall $root -Target Miko_Simple.txt
    }
    if (@(Get-ChildItem -LiteralPath $root -Filter 'Miko_Simple.txt.afap-install-*').Count -ne 1 -or
        @(Get-ChildItem -LiteralPath $root -Filter 'Miko_Simple.txt.afap-uninstall-*').Count -ne 1) {
        throw 'Duplicate backups were not deduplicated'
    }
    for ($i = 1; $i -le 6; $i++) {
        [IO.File]::WriteAllText($prune, "$config`r`n-Xmx${i}g`r`n$fr`r`n$pp")
        & $install $root -Target Miko_Simple.txt
    }
    $installBackups = @(Get-ChildItem -LiteralPath $root -Filter 'Miko_Simple.txt.afap-install-*' | Sort-Object Name -Descending)
    if ($installBackups.Count -ne 3 -or ![IO.File]::ReadAllText($installBackups[0].FullName).Contains('-Xmx6g')) {
        throw "Backup retention cap failed (count=$($installBackups.Count))"
    }
    Write-Host 'PASS player installer, agent order, idempotency, XML upgrade, backup pruning and rollback'
} finally {
    $target = (Resolve-Path $root).Path
    if ((Split-Path $target) -ne $env:TEMP -or $target -ne $root) { throw "Unexpected test path $target" }
    Remove-Item -LiteralPath $target -Recurse -Force
}
