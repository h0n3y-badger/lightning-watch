# Lightning Watch

An Android app that warns you about nearby lightning for outdoor and on-water
safety. Lightning comes from NOAA's **GOES Geostationary Lightning Mapper**
(GOES-19 east / GOES-18 west, read straight from NOAA's public open-data
buckets, no server or key), wind from **Open-Meteo**, and it raises proximity
alerts when flashes close in. GLM positions are good to about 8 km, so every
alert check treats a flash as 8 km closer than reported.

Covers the continental US, Hawaii and nearby waters (Alaska is at the edge
of the satellites' view). The base map is Natural Earth, bundled in the app
and fully offline; rebuild it with `tools/build_map.py`.

Kotlin + Jetpack Compose. Made for Pixel 7a and later (Android 13+).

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
