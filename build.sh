#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
ide=${IDE_HOME:-/opt/pycharm}
java="$ide/jbr/bin/java"
mcp="$ide/plugins/mcpserver-plugin/lib"
lib="$ide/lib"
[[ -x "$java" && -f "$mcp/intellij.mcpserver.jar" ]] || { echo "Set IDE_HOME to PyCharm 2026.3" >&2; exit 1; }
mkdir -p build/tools build/dist
fetch() {
    local name=$1 hash=$2 dest="build/tools/$1.jar"
    if [[ ! -s "$dest" ]]; then
        curl --fail --show-error --location --retry 2 -o "$dest.tmp" \
            "https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/$name/2.4.0/$name-2.4.0.jar"
        mv "$dest.tmp" "$dest"
    fi
    echo "$hash  $dest" | sha256sum --check
}
fetch kotlin-compiler 66e73eacd619c9beb7c22042117af36b443529c4d80237ee82cc4b2acb6f3d0b
fetch kotlin-build-tools-api 66917335497f9ab75a36c34b3d90bad2bc8dc256c34b2413ecd0c9467fcf597d
compiler="build/tools/*:$lib/util-8.jar:$lib/intellij.libraries.kotlinx.coroutines.core.jar:$lib/intellij.libraries.kotlin.reflect.jar:$lib/intellij.libraries.jetbrains.annotations.jar"
classpath=$(printf '%s:' "$lib"/*.jar "$mcp"/*.jar)
tmp=$(mktemp -d build/run.XXXXXXXX)
trap 'rm -rf -- "$tmp"' EXIT
compile() {
    "$java" -cp "$compiler" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
        -no-stdlib -no-reflect -jvm-target 21 -classpath "${classpath%:}" "$@"
}
compile src/main/kotlin -d "$tmp/main"
classpath="$classpath$tmp/main"
compile src/test/kotlin -Xfriend-paths="$tmp/main" -d "$tmp/tests"
"$java" --add-opens=java.desktop/javax.swing=ALL-UNNAMED -Djava.awt.headless=true -cp "$tmp/tests:$classpath" dev.mcpeditreview.TestsKt
mkdir -p "$tmp/mcp-edit-review/lib"
jar --create --file "$tmp/mcp-edit-review/lib/mcp-edit-review.jar" -C "$tmp/main" . -C src/main/resources .
cp LICENSE "$tmp/mcp-edit-review/LICENSE"
(cd "$tmp" && zip -qr mcp-edit-review.zip mcp-edit-review)
mv "$tmp/mcp-edit-review.zip" build/dist/
echo "Built build/dist/mcp-edit-review.zip"

if [[ ${1:-} == --smoke ]]; then
    compile src/smoke/kotlin -Xfriend-paths="$tmp/main" -d "$tmp/smoke"
    sandbox=$(realpath "$tmp")/ide
    mkdir -p "$sandbox"/{config,system,log,home,plugins/test/lib,temp}
    sed '/<extensions defaultExtensionNs=/a\    <appStarter id="editReviewSmoke" implementation="dev.mcpeditreview.Smoke" />' \
        src/main/resources/META-INF/plugin.xml > "$tmp/plugin.xml"
    mkdir -p "$tmp/desc/META-INF"
    cp "$tmp/plugin.xml" "$tmp/desc/META-INF/"
    jar --create --file "$sandbox/plugins/test/lib/test.jar" -C "$tmp/main" . -C "$tmp/desc" . -C "$tmp/smoke" dev
    cat > "$sandbox/idea.properties" <<PROPS
idea.config.path=$sandbox/config
idea.system.path=$sandbox/system
idea.plugins.path=$sandbox/plugins
idea.log.path=$sandbox/log
idea.is.internal=false
PROPS
    mkdir -m 700 "$sandbox/runtime"
    XDG_RUNTIME_DIR="$sandbox/runtime" HOME="$sandbox/home" PYCHARM_PROPERTIES="$sandbox/idea.properties" \
        JAVA_TOOL_OPTIONS="-Djava.awt.headless=true -Duser.home=$sandbox/home -Djava.io.tmpdir=$sandbox/temp" \
        timeout 90s "$ide/bin/pycharm.sh" editReviewSmoke
fi
