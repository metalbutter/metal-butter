#!/bin/zsh
# Builds Metal Butter. Writes only to build/ and downloads nothing.
#
#   ./build.sh MINECRAFT_JAR LIBRARIES_FOLDER
#
#   MINECRAFT_JAR      the client jar of Minecraft 26.4.1
#   LIBRARIES_FOLDER   the launcher's "libraries" folder, with Fabric Loader for 26.4.1 installed
#
# You need Xcode with the Metal toolchain and a JDK 25 (JAVA_HOME or java in the PATH).
set -euo pipefail
setopt null_glob extended_glob
(( $# == 2 )) && [[ -f $1 && -d $2 ]] || { sed -n '2,9s/^# \{0,1\}//p' "$0"; exit 2; }
GAME=${1:A}; LIBRARIES=${2:A}; cd "${0:A:h}"
OUT=$PWD/build; GEN=$OUT/gen; VERSION=$(<VERSION); PACKAGES=(door memory shader encoder terrain cull screen pace)
JDK=${JAVA_HOME:+$JAVA_HOME/bin/}
rm -rf "$OUT"; mkdir -p "$GEN" "$OUT"/{obj,air,classes,tmp,modules,jar/metalbutter/native}; export TMPDIR=$OUT/tmp
CACHE="-fmodules-cache-path=$OUT/modules"
typeset -a jobs_; wait_all() { local bad=0 j; for j in $jobs_; do wait $j || bad=1; done; jobs_=(); (( ! bad )) || { echo "BUILD FAILED"; exit 1; } }

# 1. the border between Java and native code
"${JDK}java" tools/AbiGen.java native/include "$GEN"

# 2. native library
FLAGS=(-std=c++20 -O2 -g -Wall -Wextra -Wno-unused-parameter -Wno-missing-field-initializers -fvisibility=hidden -fno-c++-static-destructors -mmacosx-version-min=26.0 -arch arm64 "$CACHE" -I native/include -I native/core -I "$GEN")
for p in core $PACKAGES; do for f in native/$p/*.mm; do arc=-fobjc-arc; [[ $f == *_mrc.mm ]] && arc=-fno-objc-arc; xcrun clang++ $FLAGS $arc -c "$f" -o "$OUT/obj/$p-${f:t:r}.o" & jobs_+=($!); done; done

# 3. shaders
for p in $PACKAGES; do for f in shaders/$p/*.metal; do xcrun metal -std=metal4.0 -O2 -Wall -fpreserve-invariance "$CACHE" -I native/include -I "${f:h}" -c "$f" -o "$OUT/air/$p-${f:t:r}.air" & jobs_+=($!); done; done
wait_all
LIB=$OUT/jar/metalbutter/native
xcrun clang++ -dynamiclib -arch arm64 -mmacosx-version-min=26.0 -install_name @rpath/libmetalbutter.dylib -Wl,-dead_strip -Wl,-S -framework Foundation -framework Metal -framework QuartzCore -framework AppKit -framework CoreGraphics "$OUT"/obj/*.o -o "$LIB/libmetalbutter.dylib"
xcrun metallib "$OUT"/air/*.air -o "$LIB/metalbutter.metallib"

# 4. Java. The folder can hold several versions of a library (GROUP/NAME/VERSION/*.jar): only the newest one of each is used, 0.20.1 before 0.9.3
all=("$LIBRARIES"/**/*.jar); jars=()
for library in "${(@u)all:h:h}"; do for version in "$library"/*(/nOn); do found=("$version"/*.jar); if (( $#found )); then jars+=($found); break; fi; done; done
# MixinExtras lies inside Fabric Loader's jar
loaders=("${(@M)jars:#*/net/fabricmc/fabric-loader/*/fabric-loader-*.jar}"); [[ -n ${loaders[1]:-} ]] || { echo "no Fabric Loader in $LIBRARIES"; exit 1; }
inner=$(unzip -Z1 "$loaders[1]" 'META-INF/jars/mixinextras-fabric*.jar'); unzip -p "$loaders[1]" "$inner" > "$GEN/mixinextras.jar"
sources=("$GEN"/java/**/*.java java/**/*.java); print -rl -- '"'${^sources}'"' > "$GEN/sources"
"${JDK}javac" -nowarn -proc:none -encoding UTF-8 -d "$OUT/classes" -cp "$GAME:$GEN/mixinextras.jar:${(j.:.)jars}" "@$GEN/sources"

# 5. jar
cp -R "$OUT"/classes/. "$OUT/jar/"; cp resources/metalbutter.*.mixins.json LICENSE "$OUT/jar/"; cp -R resources/assets "$OUT/jar/"; sed "s/\${version}/$VERSION/" resources/fabric.mod.json > "$OUT/jar/fabric.mod.json"
"${JDK}jar" --create --file "$OUT/metalbutter-$VERSION.jar" -C "$OUT/jar" .
echo "built build/metalbutter-$VERSION.jar"
