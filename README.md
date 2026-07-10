# Lightning Watch

An Android app that warns you about nearby lightning for outdoor and on-water
safety. Combines real-time strike data from **Blitzortung** with **Open-Meteo**
weather, and raises proximity alerts when strikes close in.

Kotlin + Jetpack Compose. Runs on Android 11+ (minSdk 30).

## Build

```sh
JAVA_HOME=~/.gradle/jdks/eclipse_adoptium-17-amd64-linux.2 ./gradlew assembleRelease
```

Signing config is read from a local `keystore.properties` (gitignored); without
it the release build is produced unsigned.

## Note

APK releases are attached to this repo's Releases rather than committed to the
tree. Sideloaded APKs are sometimes false-flagged by cloud drives' malware
scanners — GitHub Releases avoids that.
