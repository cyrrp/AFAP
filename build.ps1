param([string]$JdkHome, [string]$LwjglJar, [switch]$Test)
$ErrorActionPreference = 'Stop'
if (!$LwjglJar -and $env:STARSECTOR_DIR) { $LwjglJar = Join-Path $env:STARSECTOR_DIR 'starsector-core\lwjgl.jar' }
if (!$LwjglJar -or !(Test-Path -LiteralPath $LwjglJar -PathType Leaf)) {
    throw 'Set -LwjglJar to starsector-core\lwjgl.jar or STARSECTOR_DIR to the game directory.'
}
$LwjglJar = (Resolve-Path -LiteralPath $LwjglJar).Path

if (!$JdkHome) {
    $candidates = @($env:JAVA_HOME)
    foreach ($compiler in Get-Command javac.exe -All -ErrorAction SilentlyContinue) {
        $candidates += Split-Path (Split-Path $compiler.Source)
    }
    foreach ($homeDir in $candidates) {
        if ($homeDir -and (Test-Path -LiteralPath "$homeDir\bin\javac.exe") -and
            (Test-Path -LiteralPath "$homeDir\release") -and
            (Select-String '^JAVA_VERSION="2[78][."+-]' -LiteralPath "$homeDir\release")) {
            $JdkHome = $homeDir
            break
        }
    }
}
if (!$JdkHome) { throw 'Set -JdkHome to a JDK 27 or 28 directory' }
$bin = (Resolve-Path -LiteralPath "$JdkHome\bin").Path
function Invoke-JdkTool($tool) {
    & "$bin\$tool.exe" @args
    if ($LASTEXITCODE) { throw "$tool exited with code $LASTEXITCODE" }
}

$work = "$PSScriptRoot\build"
$agent = "$PSScriptRoot\agent\AFAPAgent.jar"
New-Item -ItemType Directory -Force "$work\tmp", "$PSScriptRoot\agent" | Out-Null
$oldTmp, $oldTemp = $env:TMP, $env:TEMP
$compile = @('-J-XX:-UsePerfData','--release','27','-encoding','UTF-8','-Xlint:all','-Werror')
$main = Get-ChildItem "$PSScriptRoot\src\main\java" -Recurse -Filter *.java
$libs = Get-ChildItem "$PSScriptRoot\lib\*.jar"
Push-Location $work
try {
    $env:TMP = $env:TEMP = "$work\tmp"
    foreach ($dir in 'out','tests') {
        if (Test-Path $dir) {
            $target = (Resolve-Path $dir).Path
            if ($target -ne "$work\$dir") { throw "Unexpected output path $target" }
            Remove-Item -LiteralPath $target -Recurse -Force
        }
    }
    # javac forbids --add-exports with --release. Only the compiler sees this JDK class.
    Invoke-JdkTool jar '-J-XX:-UsePerfData' xf "$bin\..\jmods\java.base.jmod" classes/jdk/internal/misc/Unsafe.class classes/jdk/internal/misc/VM.class
    Invoke-JdkTool javac @compile -cp "classes;../lib/*;$LwjglJar" -d out $main.FullName
    $pkg = 'io/github/cyrrp/afap'
    # Private resource root keeps game and mod versions of ASM and JNI independent.
    New-Item -ItemType Directory out/afap-libs | Out-Null
    Move-Item -LiteralPath "out/$pkg/LambdaCollector.class" out/afap-libs
    Push-Location out/afap-libs
    try {
        foreach ($lib in $libs) {
            Invoke-JdkTool jar '-J-XX:-UsePerfData' xf $lib.FullName org com win/amd64 META-INF/LICENSES
        }
        Copy-Item "$PSScriptRoot/lib/ASM-LICENSE.txt" .
    } finally { Pop-Location }
    Move-Item -LiteralPath out/afap-libs/org out/org
    @('Premain-Class: io.github.cyrrp.afap.AfapAgent','Can-Retransform-Classes: true','') |
        Set-Content -Encoding ascii manifest.mf
    Invoke-JdkTool jar '-J-XX:-UsePerfData' cfm $agent manifest.mf -C out .
    if ($Test) {
        $tests = Get-ChildItem ../src/test/java -Recurse -Filter *.java
        $json = Join-Path (Split-Path $LwjglJar) 'json.jar'
        if (!(Test-Path -LiteralPath $json)) { $json = Join-Path (Split-Path (Split-Path $LwjglJar)) 'starsector-core\json.jar' }
        Invoke-JdkTool javac @compile -cp "$agent;$json" -d tests $tests.FullName
        New-Item -ItemType Directory -Force tmp/game/mods,tmp/game/starsector-core | Out-Null
        '{"enabledMods":[]}' | Set-Content -Encoding ascii tmp/game/mods/enabled_mods.json
        Invoke-JdkTool java '-XX:-UsePerfData' --enable-native-access=ALL-UNNAMED "-Djava.io.tmpdir=$work\tmp" `
            "-Dafap.gameDir=$work\tmp\game" "-Dafap.cacheDir=$work\tmp\cache" "-javaagent:$agent" -ea -cp "tests;$agent;$json" io.github.cyrrp.afap.AfapCoreTest
        Invoke-JdkTool java '-XX:-UsePerfData' --enable-native-access=ALL-UNNAMED "-Djava.io.tmpdir=$work\tmp" -ea -cp "tests;$agent" io.github.cyrrp.afap.AgentTest
        & "$PSScriptRoot\src\test\InstallTest.ps1"
    }
} finally {
    $env:TMP, $env:TEMP = $oldTmp, $oldTemp
    Pop-Location
}
