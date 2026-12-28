#!/usr/bin/env bash
# Build the Linux agent from source. Pass "win" as a second argument to cross-package the Windows DLL.
set -euo pipefail
cd -- "$(dirname -- "$0")"
core=$(realpath -- "${1:?Usage: ./build.sh /path/to/directory-containing-lwjgl.jar [linux|win]}")
platform=${2:-linux}
case "$platform" in linux|win) ;; *) echo "Expected linux or win" >&2; exit 1 ;; esac
if [[ -n ${JAVA_HOME:-} ]]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
export LC_ALL=C TZ=UTC
mkdir -p build
work=$(mktemp -d "$PWD/build/compile.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
archive="$PWD/build/PatchLib-1.1.2.zip"
if [[ ! -f $archive ]]; then
    curl -fsSL https://github.com/Lukas22041/PatchLib/releases/download/1.1.2/PatchLib.zip -o "$work/PatchLib.zip"
    archive="$work/PatchLib.zip"
fi
echo "b2895b9d5d9fc7be10a5d68907a3b671e9b2acb49e77f0d27e62a62e651ba494  $archive" | sha256sum -c -
unzip -q "$archive" 'PatchLib/jars/PatchLibAgent.jar' -d "$work"
api="$core/starfarer.api.jar:$core/log4j-1.2.9.jar:$core/lwjgl.jar"
jdk=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")
jimage extract --dir="$work/compile" '--include=regex:/java.base/jdk/internal/misc/(Unsafe|VM)\.class' "$jdk/lib/modules"
mkdir "$work/empty"
mapfile -t sources < <(find src/main/java -name '*.java' | sort)
javac -encoding UTF-8 -Xlint:all -Werror -implicit:none --source-path "$work/empty" --release 27 \
    -cp "$work/compile/java.base:lib/*:$api:$work/PatchLib/jars/PatchLibAgent.jar" -d "$work/out" "${sources[@]}"
pkg=io/github/cyrrp/afap
out="$work/out"
mkdir "$out/afap-libs"
mv "$out/$pkg/LambdaCollector.class" "$out/afap-libs/"
for lib in lib/*.jar; do
    jar --extract --file "$lib" --dir "$out/afap-libs" org com "$platform/amd64" META-INF/LICENSES
done
cp lib/ASM-LICENSE.txt "$out/afap-libs/"
mv "$out/afap-libs/org" "$out/"
java -cp 'lib/*' src/build/AsmPreview.java "$out/org/objectweb/asm/ClassReader.class"
printf 'Premain-Class: io.github.cyrrp.afap.AfapAgent\nCan-Retransform-Classes: true\n\n' > "$work/manifest.mf"
target="build/$platform/agent/AFAPAgent.jar"
mkdir -p "$(dirname "$target")"
jar --create --file "$target" --manifest "$work/manifest.mf" --date=2026-01-01T00:00:00Z -C "$out" .
sha256sum "$target"
# Optionally produce a platform ZIP, e.g. AFAP_ARCHIVE=build/AFAP-0.5.1-Linux.zip.
if [[ -n ${AFAP_ARCHIVE:-} ]]; then
    python3 - "$platform" "$target" "$AFAP_ARCHIVE" <<'PY'
from pathlib import Path
import sys
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

platform, agent, archive = sys.argv[1:]
scripts = ['AFAP.sh'] if platform == 'linux' else ['AFAP.bat', 'install.ps1', 'launch.ps1', 'uninstall.ps1']
with ZipFile(archive, 'w') as bundle:
    for name in ['LICENSE', 'README.md', 'mod_info.json', 'afap.properties', *scripts, 'agent/AFAPAgent.jar']:
        entry = ZipInfo('AFAP/' + name, (2026, 1, 1, 0, 0, 0))
        entry.external_attr = (0o100755 if name.endswith('.sh') else 0o100644) << 16
        data = Path(agent if name.endswith('.jar') else name).read_bytes()
        bundle.writestr(entry, data, compress_type=ZIP_DEFLATED)
PY
    sha256sum "$AFAP_ARCHIVE"
fi
