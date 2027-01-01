#!/bin/sh
# Logic tests for the IPTV classes (no Android needed): Xtream address handling, the M3U reader, the audio delay line,
# and the local addon over real HTTP. org.json is stubbed (the classes under test that parse JSON are not run here).
set -e; D=$(cd "$(dirname "$0")" && pwd); J=$D/../../android-phone/app/src/main/java/app/stremioorigin/phone; O=$(mktemp -d)
mkdir -p $O/src/app/stremioorigin/phone $O/src/org && cp -r $D/stub_org/json $O/src/org/
cp $J/XtreamClient.java $J/M3u.java $J/DelayLine.java $J/XtreamAddon.java $J/Quality4k.java $D/T.java $D/T2.java $O/src/app/stremioorigin/phone/
printf 'package app.stremioorigin.phone;\nclass LicenseManager { static void setIptv(String s) {} }\n' > $O/src/app/stremioorigin/phone/LicenseManager.java
JAVAC="javac"; command -v javac >/dev/null 2>&1 || JAVAC="java -m jdk.compiler/com.sun.tools.javac.Main"
$JAVAC -nowarn -d $O/out $(find $O/src -name '*.java') 2>&1 | grep -v '^Note' || true
java -cp $O/out app.stremioorigin.phone.T | tail -1; java -cp $O/out app.stremioorigin.phone.T2 | tail -1
