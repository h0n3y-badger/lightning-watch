# Lightning Watch

Tells you when to take shelter from lightning. Made for Pixel 7a and later
(Android 13+), for anyone outdoors or on the water in the US.

Install it, tap **Start watching**, allow location and notifications. That's
the whole setup: no account, no key, no server.

- **Take shelter now** when lightning is within 30 km (19 mi), and **all
  clear** after 30 watched minutes without any.
- **Storm heading your way** when a storm is likely to reach you within the
  hour. The forecast runs on the phone.
- A map with recent lightning and rain, the wind, and today's chance of thunder.

It is a helper, not a guarantee: the satellite misses some flashes, and phones
lose signal. If you hear thunder, go inside.

## Where the data comes from

Everything is public and free to use, alerts included.

| What | Source |
|---|---|
| Lightning | NOAA GOES-19 / GOES-18 Geostationary Lightning Mapper, from NOAA's open-data buckets |
| Wind, thunder chance | US National Weather Service API |
| Rain radar | NOAA MRMS map service |
| Map, town names | Natural Earth, bundled with the app |

Lightning positions are good to about 8 km, so every flash counts as 8 km
closer than reported. Your location leaves the phone only as a 1 km grid point
for the weather service and as the map area for radar images. Not affiliated
with or endorsed by NOAA.

## Battery

The app sleeps. An alarm wakes it, it does about a second of work, and it
sleeps again: every 10 minutes when the weather service sees no chance of
thunder, every 5 when thunder is possible, and up to once a minute with
lightning close by. It uses low-power location and reads only the 7% of each
satellite file it needs.

## The forecast

`tools/model` holds everything: the downloader for NOAA's lightning archive,
the training script, and `report.txt` with how well it does on 2026 storms it
never saw, including where it falls short. It is a 37,000-parameter network
written out in plain Kotlin (`StormModel.kt`).

```sh
javac -d /tmp/c app/src/main/java/com/honeybadger/lightningwatch/GlmReader.java tools/model/Collect.java
java -cp /tmp/c Collect fetch noaa-goes16 data/train tools/model/windows-train-goes16.txt
java -cp /tmp/c Collect fetch noaa-goes19 data/train tools/model/windows-train.txt
java -cp /tmp/c Collect fetch noaa-goes19 data/test tools/model/windows-test.txt
python tools/model/train.py data out     # needs numpy and PyTorch
python tools/model/replay.py data out
```

## Build

```sh
./gradlew testDebugUnitTest assembleDebug
```

`tools/release.sh` tests, builds, signs and checks a release in one go. The
base map (`map.bin`) is rebuilt from Natural Earth with `tools/build_map.py`.
