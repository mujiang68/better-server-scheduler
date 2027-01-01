#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
JDK_BIN="${JDK_BIN:-/usr/lib/jvm/java-21-openjdk-amd64/bin}"
JAVAC="$JDK_BIN/javac"
JAR="$JDK_BIN/jar"
JAVA="$JDK_BIN/java"
DEPS="$ROOT/deps"
OUT_DIR="${OUT_DIR:-$ROOT/release}"
BUILD="$ROOT/build-linux"
CLASSES="$BUILD/classes"
STUB_SRC="$BUILD/stub-src"
STUB_CLASSES="$BUILD/stub-classes"
rm -rf "$BUILD"
mkdir -p "$CLASSES" "$STUB_SRC/net/neoforged/api/distmarker" "$STUB_SRC/net/neoforged/fml/common" "$STUB_SRC/net/minecraftforge/fml/common" "$STUB_CLASSES" "$OUT_DIR"

cat > "$STUB_SRC/net/neoforged/api/distmarker/Dist.java" <<'EOF'
package net.neoforged.api.distmarker;
public enum Dist { CLIENT, DEDICATED_SERVER }
EOF
cat > "$STUB_SRC/net/neoforged/fml/common/Mod.java" <<'EOF'
package net.neoforged.fml.common;
import java.lang.annotation.*;
import net.neoforged.api.distmarker.Dist;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Mod {
    String value();
    Dist[] dist() default {};
    String[] depends() default {};
}
EOF
cat > "$STUB_SRC/net/minecraftforge/fml/common/Mod.java" <<'EOF'
package net.minecraftforge.fml.common;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Mod { String value(); }
EOF
"$JAVAC" -encoding UTF-8 -nowarn -proc:none --release 17 -d "$STUB_CLASSES" $(find "$STUB_SRC" -name '*.java')

find_dep() { ls "$DEPS"/$1 2>/dev/null | head -1; }
PAPER=$(find_dep 'paper-api-*.jar')
FABRIC=$(find_dep 'fabric-loader-*.jar')
FORGE1201=$(find_dep 'forge-1.20.1-*-universal.jar')
EB6=$(find_dep 'eventbus-6.*.jar')
FORGE_NEW=$(find_dep 'forge-1.21.11-*-universal.jar')
EB7=$(find_dep 'eventbus-7.*.jar')
JNA=$(find_dep 'jna-*.jar')

JAVA_ROOT="$ROOT/src/main/java"
CORE=$(find "$JAVA_ROOT/cn/mcfuyao/scheduler/core" -name '*.java')
BUKKIT="$JAVA_ROOT/cn/mcfuyao/scheduler/bukkit/FuyaoServerSchedulerPlugin.java"
FABRIC_SRC="$JAVA_ROOT/cn/mcfuyao/scheduler/fabric/FuyaoFabricMod.java"
FORGE_ENTRY="$JAVA_ROOT/cn/mcfuyao/scheduler/forge/FuyaoForgeMod.java"
FORGE_LEGACY="$JAVA_ROOT/cn/mcfuyao/scheduler/forge/ForgeLegacyAdapter.java"
FORGE26="$JAVA_ROOT/cn/mcfuyao/scheduler/forge/Forge26Adapter.java"
NEOFORGE="$JAVA_ROOT/cn/mcfuyao/scheduler/neoforge/FuyaoNeoForgeMod.java"

compile() {
  local release="$1" cp="$2" label="$3"; shift 3
  "$JAVAC" -encoding UTF-8 -nowarn -proc:none --release "$release" -d "$CLASSES" -cp "$CLASSES:$cp" "$@"
  echo "compiled $label"
}
compile 17 "$PAPER:$FABRIC:$JNA" "core-bukkit-fabric" $CORE "$BUKKIT" "$FABRIC_SRC"
compile 17 "$STUB_CLASSES:$FORGE1201:$EB6:$JNA" "forge-legacy" "$FORGE_ENTRY" "$FORGE_LEGACY"
compile 17 "$STUB_CLASSES" "neoforge" "$NEOFORGE"
compile 21 "$FORGE_NEW:$EB7" "forge26" "$FORGE26"

OUT_JAR="$OUT_DIR/FuyaoServerScheduler-3.0.6.jar"
OUT_FORGE="$OUT_DIR/FuyaoServerScheduler-Forge-3.0.6.jar"
UNIV="$BUILD/stage-universal"
FORGESTAGE="$BUILD/stage-forge"
rm -rf "$UNIV" "$FORGESTAGE"; mkdir -p "$UNIV" "$FORGESTAGE"
cp -a "$CLASSES"/. "$UNIV"/
rm -rf "$UNIV/cn/mcfuyao/scheduler/forge"
(cd "$UNIV" && "$JAR" xf "$JNA")
find "$UNIV" -type f \( -name '*.SF' -o -name '*.DSA' -o -name '*.RSA' \) -delete
rm -f "$UNIV/META-INF/MANIFEST.MF"
cp -a "$ROOT/src/main/resources"/. "$UNIV"/
rm -f "$UNIV/META-INF/mods.toml"
rm -f "$OUT_JAR"
(cd "$UNIV" && "$JAR" --create --file "$OUT_JAR" -C . .)

cp -a "$CLASSES"/. "$FORGESTAGE"/
rm -rf "$FORGESTAGE/cn/mcfuyao/scheduler/bukkit" "$FORGESTAGE/cn/mcfuyao/scheduler/fabric" "$FORGESTAGE/cn/mcfuyao/scheduler/neoforge"
cp -a "$ROOT/src/main/resources"/. "$FORGESTAGE"/
rm -f "$FORGESTAGE/plugin.yml" "$FORGESTAGE/config.yml" "$FORGESTAGE/fabric.mod.json" "$FORGESTAGE/META-INF/neoforge.mods.toml"
rm -f "$OUT_FORGE"
(cd "$FORGESTAGE" && "$JAR" --create --file "$OUT_FORGE" -C . .)

cp "$ROOT/src/main/resources/config.example.properties" "$OUT_DIR/config.example.properties"
cp "$ROOT/src/main/resources/config.yml" "$OUT_DIR/config.example.yml"
ls -l "$OUT_JAR" "$OUT_FORGE"
sha256sum "$OUT_JAR" "$OUT_FORGE"
"$JAVA" -Dfile.encoding=UTF-8 -cp "$OUT_JAR" cn.mcfuyao.scheduler.core.SelfTest
