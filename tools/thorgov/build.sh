#!/bin/sh
# Builds thorgov.dex into the thor_tuner module folder. Self-check: app_process / ThorGov test
cd "$(dirname "$0")"
export JAVA_HOME="$PWD/../jdk-21.0.13.1+2"; export PATH="$JAVA_HOME/bin:$PATH"
rm -rf classes stubcls && mkdir classes stubcls
javac -nowarn --release 8 -d stubcls $(find stubs -name '*.java') || exit 1
javac -nowarn --release 8 -encoding UTF-8 -cp stubcls -d classes ThorGov.java Deck.java ThorPanel.java || exit 1
java -cp ../r8.jar com.android.tools.r8.D8 --release --min-api 29 --output . classes/*.class || exit 1
cp classes.dex ../../magisk_modules/thor_tuner/thorgov.dex && echo built
