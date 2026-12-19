$ErrorActionPreference = 'Stop'

function Find-FasterRenderingJava {
    # fr.exe and fr.bat use the game's jre, even if a newer JDK is installed.
    $candidates = @('..\jre\bin\java.exe')
    foreach ($pattern in 'jdk-28*','jdk-27*','jdk') {
        foreach ($dir in Get-ChildItem .. -Directory -Filter $pattern) {
            $candidates += "$($dir.FullName)\bin\java.exe"
        }
    }
    if ($env:JAVA_HOME) { $candidates += "$env:JAVA_HOME\bin\java.exe" }
    $candidates += (Get-Command java.exe -CommandType Application -All -ErrorAction SilentlyContinue).Source
    foreach ($exe in $candidates) {
        if ($exe -and (Test-Path -LiteralPath $exe -PathType Leaf) -and
            (Get-Item -LiteralPath $exe).VersionInfo.FileMajorPart -ge 27) { return $exe }
    }
    throw 'Cannot find Java 27 or later for fr.vmparams. Check the game jre or JAVA_HOME.'
}

Push-Location -LiteralPath "$PSScriptRoot\..\..\starsector-core"
try {
    $rouge = '..\Miko_Rouge.bat'
    if (Test-Path -LiteralPath $rouge -PathType Leaf) {
        # Read the generated command directly so its "pause" cannot swallow exit 79.
        $config = '..\Miko_Simple.txt'
        $pattern = '^\s*"?(\.\.\\[^"\\]+\\bin\\java\.exe)"?\s+@\.\.\\Miko_Simple\.txt\s*$'
        $commands = @(Select-String -LiteralPath $rouge -Pattern $pattern)
        if ($commands.Count -ne 1) { throw 'Cannot identify the Java command in Miko_Rouge.bat. Re-run Configure_Me.cmd.' }
        $java = $commands[0].Matches[0].Groups[1].Value
    } else {
        $config = 'fr.vmparams'
        $java = Find-FasterRenderingJava
    }
    foreach ($file in $java,$config) {
        if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing launch file: $file" }
    }
    Write-Host "Launching Starsector: $java @$config"
    & $java "@$config"
    if ($LASTEXITCODE -eq 79) {
        Write-Host 'AFAP restore failed. Starting once with AFAP disabled.'
        & $java '-Dafap.enabled=false' "@$config"
    }
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
