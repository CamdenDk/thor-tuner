#!/bin/sh
# Builds thordsp.dex into the magisk module folder.
cd "$(dirname "$0")"
export JAVA_HOME="$PWD/../jdk-21.0.13.1+2"; export PATH="$JAVA_HOME/bin:$PATH"
rm -rf classes stubcls && mkdir classes stubcls
javac -nowarn --release 8 -d stubcls $(find stubs -name '*.java') || exit 1
javac -nowarn --release 8 -cp stubcls -d classes ThorDsp.java || exit 1
java -cp ../r8.jar com.android.tools.r8.D8 --release --min-api 29 --output . classes/*.class || exit 1
cp classes.dex ../../magisk_modules/thor_louder_speaker/thordsp.dex && cp classes.dex ../../magisk_modules/thor_tuner/thordsp.dex && echo built
