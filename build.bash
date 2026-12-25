#!/bin/bash

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
BUILD_DIR="${BUILD_DIR:-$ROOT/build}"
MINECRAFT_JAR="${1:-${MINECRAFT_JAR:-$ROOT/inputs/minecraft-a1.1.2_01-client.jar}}"
OUT_JAR="${OUT_JAR:-$BUILD_DIR/AlphaMiningFix-1.0.jar}"

fail() { printf '%s\n' "$*" >&2; exit 1; }
for tool in javac java jar od; do
    command -v "$tool" >/dev/null 2>&1 || fail "Required build tool not found: $tool"
done
[[ -f "$ROOT/inputs/BaseMod.class" ]] || fail 'The matching ModLoader BaseMod.class compile reference is missing.'
[[ -f "$MINECRAFT_JAR" ]] || fail 'Pass the original Minecraft Alpha 1.1.2_01 client JAR as the first argument.'

rm -rf "$BUILD_DIR/classes" "$BUILD_DIR/patcher"
mkdir -p "$BUILD_DIR/classes" "$BUILD_DIR/patcher"

if javac -help 2>&1 | grep -q -- '--release'; then
    JAVAC_TARGET=(--release 8 -Xlint:-options)
else
    JAVAC_TARGET=(-source 1.8 -target 1.8 -Xlint:-options)
fi

javac "${JAVAC_TARGET[@]}" -proc:none -g:none \
    -d "$BUILD_DIR/patcher" "$ROOT/tools/PatchControllers.java"
javac "${JAVAC_TARGET[@]}" -proc:none -g:none \
    -classpath "$ROOT/inputs" -d "$BUILD_DIR/classes" \
    "$ROOT/src/mod_AlphaMiningFix.java"

java -cp "$BUILD_DIR/patcher" PatchControllers \
    "$MINECRAFT_JAR" "$BUILD_DIR/classes"

expected_classes=$'ia.class\nmod_AlphaMiningFix.class\nnj.class'
actual_classes="$(cd "$BUILD_DIR/classes" && find . -type f -name '*.class' -print | sed 's#^./##' | LC_ALL=C sort)"
[[ "$actual_classes" == "$expected_classes" ]] || fail 'Build output contains missing or unexpected classes.'

class_version() {
    local file="$1" bytes
    read -r -a bytes < <(od -An -tu1 -N8 "$file")
    [[ "${bytes[0]} ${bytes[1]} ${bytes[2]} ${bytes[3]}" == '202 254 186 190' ]] || fail "Invalid class file: $file"
    printf '%s\n' "$((bytes[6] * 256 + bytes[7]))"
}
[[ "$(class_version "$BUILD_DIR/classes/mod_AlphaMiningFix.class")" == 52 ]] || fail 'The ModLoader entry class is not Java 8 bytecode.'
[[ "$(class_version "$BUILD_DIR/classes/ia.class")" == 49 ]] || fail 'The patched single-player controller has an unexpected class version.'
[[ "$(class_version "$BUILD_DIR/classes/nj.class")" == 49 ]] || fail 'The patched multiplayer controller has an unexpected class version.'

mkdir -p "$(dirname -- "$OUT_JAR")"
rm -f "$OUT_JAR"
jar cMf "$OUT_JAR" \
    -C "$BUILD_DIR/classes" mod_AlphaMiningFix.class \
    -C "$BUILD_DIR/classes" ia.class \
    -C "$BUILD_DIR/classes" nj.class \
    -C "$ROOT" LICENSE.txt

printf 'Built: %s\n' "$OUT_JAR"
