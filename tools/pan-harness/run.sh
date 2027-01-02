#!/usr/bin/env bash
# Runs the app stabilizer's path planner (the app's own Kotlin code) over simulated handheld pans with
# a known truth and prints jitter/jump tables (see README.md).
#   run.sh [motion.csv ...]        the tables; motion.py CSVs of real clips are replayed as camera motion
#   run.sh trip                    10x -> 0.5x -> 10x with lens changes, wrong lens data and stalls
#   run.sh shake [x.stabilizer.gz]  how much shake the crop takes; with the gyro of a phone clip as the hand
#   run.sh choice x.stabilizer.gz   unmeasured gyro offsets at several zooms, and walking: when to leave it to the phone
#   run.sh delay|delaysim|delayhand ...   the gyro's delay from the picture (README.md)
#   run.sh viewfinder [x.stabilizer.gz ...]   how much the viewfinder is steadied, and how far it trails a pan
#   run.sh tune                    a sweep of the planner's settings
#   run.sh clip x.stabilizer.gz [x.csv]   a phone clip's test data; with motion.py's CSV of the video also
#                                  the gyro's clock offset and the focal length error
#   run.sh export path.csv         one simulated pan for render.py
#
# Needs a JDK 17+ and Gradle's bundled Kotlin compiler (any ./gradlew run downloads it), or
# KOTLIN_LIB pointing at a directory with kotlin-compiler-embeddable*.jar and its libraries.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
lib="${KOTLIN_LIB:-$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/wrapper/dists" -name 'kotlin-compiler-embeddable*.jar' -printf '%h\n' | sort -V | tail -1)}"
cp="$(find "$lib" -maxdepth 1 \( -name 'kotlin*.jar' -o -name 'annotations*.jar' -o -name 'trove4j*.jar' -o -name 'kotlinx-coroutines*.jar' \) -printf '%p:')"
std="$(find "$lib" -maxdepth 1 -name 'kotlin-stdlib-[0-9]*.jar' | head -1)"
mkdir -p "$here/build"
java -Xmx600m -cp "$cp" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -nowarn -cp "$std" -d "$here/build/classes" \
    "$repo"/app/src/main/java/com/fearmikey/camera/domain/stabilizer/*.kt \
    "$repo"/app/src/test/java/com/fearmikey/camera/domain/stabilizer/PanSimulation.kt \
    "$repo"/app/src/test/java/com/fearmikey/camera/domain/stabilizer/ZoomTrip.kt "$here/Main.kt" "$here/Clip.kt" "$here/Trip.kt" "$here/Delay.kt" "$here/Viewfinder.kt"
java -Xmx300m -cp "$here/build/classes:$std" com.fearmikey.camera.domain.stabilizer.MainKt "$@"
