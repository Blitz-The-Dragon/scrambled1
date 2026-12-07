# Bus Tracker

An Android app that shows live bus (and other transit vehicle) positions on a map for wherever you are.

## How it works

1. **Pick an area.** Use your location (◎ button), search for a place, or long-press anywhere on the map.
2. **Find feeds.** The app downloads the [Mobility Database](https://mobilitydatabase.org) catalog of transit feeds (cached for 3 days) and picks the GTFS-Realtime *vehicle position* feeds whose service area covers that spot.
3. **Show vehicles.** Each feed is fetched every 20 seconds and decoded directly from the GTFS-Realtime protobuf format. Buses are drawn as coloured badges with their route and an arrow for direction of travel. Tap one for details.

Some agencies require a free API key. The list button shows every feed found for the area and its status; tap a feed that needs a key to paste one in (there's a link to the agency's sign-up page).

Coverage depends on which agencies publish open real-time data. Big cities are usually well covered; some areas have nothing listed yet.

## Building

Requires JDK 17. From the project folder:

```
./gradlew assembleRelease   # unsigned release APK in app/build/outputs/apk/release/
./gradlew assembleDebug     # debug APK, ready to install
./gradlew testReleaseUnitTest
```

`LIVE_TESTS=1 ./gradlew testReleaseUnitTest` also checks the real catalog and a sample of live feeds.

The GitHub Actions workflow in `.github/workflows/build-apk.yml` builds both APKs on every push to its branch, uploads them as a workflow artifact, and also pushes them to a `<branch>-apk` branch. Change the branch name under `on: push` to match yours.

## Code map

- `data/FeedCatalog.kt` – parses the catalog CSV and matches feeds to a location
- `data/GtfsRealtime.kt` – minimal protobuf reader for GTFS-Realtime vehicle positions
- `data/Http.kt`, `data/Csv.kt`, `data/Format.kt` – networking, CSV parsing, display helpers
- `VehicleOverlay.kt` – draws all vehicles on the map in one pass and handles taps
- `MainActivity.kt` – map, location, search, refresh loop, feed list and API keys

## Credits

Feed directory: Mobility Database by MobilityData. Map: © OpenStreetMap contributors, tiles © CARTO. Map view: osmdroid.
