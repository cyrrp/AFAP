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
# Compile only the files supplied explicitly. PatchLib's JAR also contains Java sources.
$compilerFlags = @('-J-XX:-UsePerfData','-encoding','UTF-8','-Xlint:all','-Werror',
                   '-implicit:none','--source-path',"$work\empty-source-path")
$compile = $compilerFlags + @('--release','27')
$main = Get-ChildItem "$PSScriptRoot\src\main\java" -Recurse -Filter *.java
$libs = Get-ChildItem "$PSScriptRoot\lib\*.jar"
Push-Location $work
try {
    $env:TMP = $env:TEMP = "$work\tmp"
    New-Item -ItemType Directory -Force "$work\empty-source-path" | Out-Null
    # Compile-only. Never put PatchLib (or its relocated Byte Buddy) on the game's classpath.
    $core = Split-Path $LwjglJar
    $archive = "$work\PatchLib-1.1.2.zip"
    if (!(Test-Path -LiteralPath $archive)) {
        Invoke-WebRequest -UseBasicParsing -Uri 'https://github.com/Lukas22041/PatchLib/releases/download/1.1.2/PatchLib.zip' -OutFile "$archive.tmp"
        Move-Item -LiteralPath "$archive.tmp" -Destination $archive
    }
    if ((Get-FileHash -LiteralPath $archive).Hash -ne 'B2895B9D5D9FC7BE10A5D68907A3B671E9B2ACB49E77F0D27E62A62E651BA494') {
        throw "Unexpected PatchLib archive at $archive"
    }
    Expand-Archive -LiteralPath $archive -DestinationPath "$work\patchlib" -Force
    $patchMod = "$work\patchlib\PatchLib"
    $patchAgent = "$patchMod\jars\PatchLibAgent.jar"
    $api = "$core\starfarer.api.jar;$core\log4j-1.2.9.jar"
    foreach ($dir in 'out','tests') {
        if (Test-Path $dir) {
            $target = (Resolve-Path $dir).Path
            if ($target -ne "$work\$dir") { throw "Unexpected output path $target" }
            Remove-Item -LiteralPath $target -Recurse -Force
        }
    }
    # javac forbids --add-exports with --release. Some JDK distributions omit jmods.
    Invoke-JdkTool jimage '-J-XX:-UsePerfData' extract --dir=compile `
        '--include=regex:/java.base/jdk/internal/misc/(Unsafe|VM)\.class' "$bin\..\lib\modules"
    Invoke-JdkTool javac @compile -cp "compile/java.base;../lib/*;$LwjglJar;$api;$patchAgent" -d out $main.FullName
    if (Get-ChildItem out -Exclude io) { throw 'Unexpected compile-only classes in AFAP output' }
    $pkg = 'io/github/cyrrp/afap'
    # JNI stays private. ASM moves to the agent's classpath root below.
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
    # Patch the extracted reader only. The official build dependencies stay intact.
    Invoke-JdkTool java '-XX:-UsePerfData' -cp '../lib/*' ../src/build/AsmPreview.java out/org/objectweb/asm/ClassReader.class
    @('Premain-Class: io.github.cyrrp.afap.AfapAgent','Can-Retransform-Classes: true','') |
        Set-Content -Encoding ascii manifest.mf
    Invoke-JdkTool jar '-J-XX:-UsePerfData' cfm $agent manifest.mf -C out .
    if ($Test) {
        $tests = Get-ChildItem ../src/test/java -Recurse -Filter *.java
        $json = Join-Path (Split-Path $LwjglJar) 'json.jar'
        if (!(Test-Path -LiteralPath $json)) { $json = Join-Path (Split-Path (Split-Path $LwjglJar)) 'starsector-core\json.jar' }
        Invoke-JdkTool javac @compile -cp "$agent;$json;$api;$patchAgent" -d tests $tests.FullName
        New-Item -ItemType Directory -Force tmp/game/mods,tmp/game/starsector-core | Out-Null
        '{"enabledMods":[]}' | Set-Content -Encoding ascii tmp/game/mods/enabled_mods.json
        Invoke-JdkTool java '-XX:-UsePerfData' --enable-native-access=ALL-UNNAMED "-Djava.io.tmpdir=$work\tmp" `
            "-Dafap.gameDir=$work\tmp\game" "-Dafap.cacheDir=$work\tmp\cache" "-javaagent:$agent" -ea -cp "tests;$agent;$json" io.github.cyrrp.afap.AfapCoreTest
        Invoke-JdkTool java '-XX:-UsePerfData' --enable-native-access=ALL-UNNAMED "-Djava.io.tmpdir=$work\tmp" -ea -cp "tests;$agent" io.github.cyrrp.afap.AgentTest
        # Exercise mods built for the running JDK, including class file major 72 on JDK 28.
        Invoke-JdkTool javac @compilerFlags -cp $patchAgent -d tests/fixture-mod "$PSScriptRoot\src\test\patchlib\Fixture.java"
        Invoke-JdkTool jar '-J-XX:-UsePerfData' cf fixture.jar -C tests/fixture-mod .
        Invoke-JdkTool java '-XX:-UsePerfData' "-Djava.io.tmpdir=$work\tmp" -ea `
            -cp "$work\tests;$agent;$api;$LwjglJar;$core\lwjgl_util.jar;$json" `
            io.github.cyrrp.afap.PatchLibTest run $patchMod $agent
        & "$PSScriptRoot\src\test\InstallTest.ps1"
    }
} finally {
    $env:TMP, $env:TEMP = $oldTmp, $oldTemp
    Pop-Location
}
