# Bus Tracker

An Android app that shows live bus (and other transit vehicle) positions on a map for wherever you are. It works out of the box: no accounts and no API keys.

## How it works

1. **Pick an area.** Use your location (◎ button), search for a place, or long-press anywhere on the map.
2. **Find feeds.** The app looks up open GTFS-Realtime *vehicle position* feeds whose service area covers that spot. Feeds that need an API key are skipped.
3. **Show vehicles.** Each feed is fetched every 20 seconds and decoded directly from the GTFS-Realtime protobuf format. Buses are drawn as coloured badges with their route and an arrow for direction of travel. Tap one for details. Feeds whose vehicles are all more than 60 km away are hidden.

The list button shows every feed found for the area and its status.

Coverage depends on which agencies publish open real-time data. Big cities are usually well covered; some areas have nothing yet, and agencies that only offer data behind an API key (for example Chicago's CTA) aren't shown.

## Where the feed list comes from

- **Mobility Database** (`feeds_v2.csv`), downloaded by the app and kept for 3 days.
- **Transitland Atlas**, for open feeds the Mobility Database lacks or lists as needing a key.

`tools/build_feed_bundle.py` combines both into `app/src/main/assets/feeds_bundled.csv`, which ships inside the app. It checks each extra Transitland feed by fetching it and places it on the map using the matching schedule feed, the current vehicle positions, or the geohash in its Transitland ID. The app uses the live Mobility Database catalog plus the bundled Transitland feeds, and falls back to the bundled copy of everything if the catalog can't be downloaded.

```
python3 tools/build_feed_bundle.py ATLAS_DIR feeds_v2.csv app/src/main/assets/feeds_bundled.csv
```

## Building

Requires JDK 17. From the project folder:

```
./gradlew assembleRelease   # unsigned release APK in app/build/outputs/apk/release/
./gradlew assembleDebug     # debug APK, ready to install
./gradlew testReleaseUnitTest
```

`LIVE_TESTS=1 ./gradlew testReleaseUnitTest` also checks the real catalog and a sample of live feeds.

The GitHub Actions workflow in `.github/workflows/build-apk.yml` regenerates the bundled feed list, builds both APKs on every push to its branch, uploads them as a workflow artifact, and also pushes them to a `<branch>-apk` branch. Change the branch name under `on: push` to match yours.

## Code map

- `data/FeedCatalog.kt` – parses feed lists and matches feeds to a location
- `data/GtfsRealtime.kt` – minimal protobuf reader for GTFS-Realtime vehicle positions
- `data/Http.kt`, `data/Csv.kt`, `data/Geo.kt`, `data/Format.kt` – networking, CSV parsing, distances, display helpers
- `VehicleOverlay.kt` – draws all vehicles on the map in one pass and handles taps
- `MainActivity.kt` – map, location, search, refresh loop and feed list
- `tools/build_feed_bundle.py` – builds the feed list shipped with the app

## Credits

Feed directories: Mobility Database by MobilityData, and Transitland Atlas by Interline Technologies. Map: © OpenStreetMap contributors, tiles © CARTO. Map view: osmdroid.
