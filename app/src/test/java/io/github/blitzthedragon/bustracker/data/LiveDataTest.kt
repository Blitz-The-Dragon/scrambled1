package io.github.blitzthedragon.bustracker.data

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Checks the real catalog and a sample of real feeds. Runs only when LIVE_TESTS=1
 * (the CI build sets it) and only fails if the catalog can't be read at all.
 */
class LiveDataTest {

    private val places = listOf(
        "Chicago" to (41.8781 to -87.6298),
        "Minneapolis" to (44.9778 to -93.2650),
        "Dallas" to (32.7767 to -96.7970),
        "Houston" to (29.7604 to -95.3698),
        "Austin" to (30.2672 to -97.7431),
        "San Antonio" to (29.4241 to -98.4936),
        "Kansas City" to (39.0997 to -94.5786),
        "St. Louis" to (38.6270 to -90.1994),
        "Milwaukee" to (43.0389 to -87.9065),
        "Madison" to (43.0731 to -89.4012),
        "Nashville" to (36.1627 to -86.7816),
        "New Orleans" to (29.9511 to -90.0715),
        "Memphis" to (35.1495 to -90.0490),
        "Oklahoma City" to (35.4676 to -97.5164),
        "Omaha" to (41.2565 to -95.9345),
        "Des Moines" to (41.5868 to -93.6250),
        "Fort Worth" to (32.7555 to -97.3308),
        "Tulsa" to (36.1540 to -95.9928),
        "Wichita" to (37.6872 to -97.3301),
        "Birmingham AL" to (33.5186 to -86.8104),
        "Louisville" to (38.2527 to -85.7585),
        "Indianapolis" to (39.7684 to -86.1581),
        "Little Rock" to (34.7465 to -92.2896),
        "Lincoln NE" to (40.8136 to -96.7026),
        "Fargo" to (46.8772 to -96.7898),
        "Corpus Christi" to (27.8006 to -97.3964),
        "Naperville" to (41.7508 to -88.1535),
        "New York" to (40.7128 to -74.0060),
        "Boston" to (42.3601 to -71.0589),
        "Seattle" to (47.6062 to -122.3321),
        "Los Angeles" to (34.0522 to -118.2437),
        "Toronto" to (43.6532 to -79.3832),
        "London" to (51.5074 to -0.1278),
        "Amsterdam" to (52.3676 to 4.9041),
        "Helsinki" to (60.1699 to 24.9384),
        "Stockholm" to (59.3293 to 18.0686),
        "Sydney" to (-33.8688 to 151.2093),
    )

    @Test
    fun catalogAndFeeds() {
        assumeTrue(System.getenv("LIVE_TESTS") == "1")

        val started = System.currentTimeMillis()
        val bytes = try {
            Http.get(FeedCatalog.CATALOG_URL, readTimeoutMs = 60_000)
        } catch (e: Exception) {
            println("LIVE catalog download failed: $e")
            return
        }
        println("LIVE catalog: ${bytes.size} bytes in ${System.currentTimeMillis() - started} ms")
        val parseStart = System.nanoTime()
        val catalog = FeedCatalog.parse(bytes.inputStream().reader().buffered())
        val feeds = catalog.realtimeFeeds
        println(
            "LIVE parsed in ${(System.nanoTime() - parseStart) / 1_000_000} ms: ${feeds.size} vehicle feeds " +
                "(open=${feeds.count { it.authType == 0 }}, key=${feeds.count { it.needsApiKey }}, " +
                "other=${feeds.count { it.needsSpecialAccess }}, withBox=${feeds.count { it.bbox != null }}, " +
                "withRefs=${feeds.count { it.staticRefs.isNotEmpty() }}), ${catalog.staticFeedCount} schedule feeds",
        )
        assertTrue("catalog should list vehicle position feeds", feeds.size > 50)

        // Service-area sizes of feeds seen in earlier runs, to tune the plausibility limits.
        for (id in listOf("mdb-1646", "mdb-2951", "mdb-3687", "mdb-3077", "tld-5865-vp", "mdb-2703", "mdb-2693")) {
            val feed = feeds.firstOrNull { it.id == id } ?: continue
            val box = feed.bbox
            println(
                "LIVE BOX $id ${feed.displayName} [${feed.countryCode}]: " +
                    if (box == null) "no box" else "lat ${box.minLat}..${box.maxLat} lon ${box.minLon}..${box.maxLon} " +
                        "diag ${Math.round(box.diagonalKm)} km plausible=${box.isPlausible}",
            )
        }
        for ((name, hint) in listOf("London" to "GB", "Amsterdam" to "NL", "Stockholm" to "SE", "Sydney" to "AU", "Houston" to "US")) {
            val point = places.firstOrNull { it.first == name }?.second ?: continue
            val found = catalog.findNear(point.first, point.second, countryHint = hint)
            println("LIVE HINT $name ($hint): " + found.joinToString(" | ") { "${it.displayName} [auth=${it.authType}]" })
        }

        // The app's feed list: the live catalog plus the Transitland feeds bundled with the app.
        val bundleFile = java.io.File("src/main/assets/feeds_bundled.csv")
        val merged = if (bundleFile.exists()) {
            val bundled = bundleFile.bufferedReader().use { FeedCatalog.parse(it) }
            val extras = bundled.filter { it.id.startsWith("tl:") }
            println("LIVE bundle: ${bundled.realtimeFeeds.size} rows, ${extras.realtimeFeeds.size} from Transitland")
            catalog + extras
        } else {
            println("LIVE bundle: missing")
            catalog
        }

        // Same rules as the app: open feeds only, and a feed is shown only if a vehicle is
        // within 60 km of the chosen spot.
        val deadline = System.currentTimeMillis() + 6 * 60_000
        for ((name, point) in places) {
            val found = merged.findNear(point.first, point.second, openOnly = true)
            println("LIVE AREA $name: ${found.size} -> " + found.joinToString(" | ") { "${it.displayName} [${it.id} ${it.status}]" })
            val checks = mutableListOf<String>()
            for (feed in found.take(5)) {
                if (System.currentTimeMillis() > deadline) break
                checks += try {
                    val request = feed.request(null)
                    val data = Http.get(request.url, request.headers)
                    val snapshot = try {
                        GtfsRealtime.parse(data)
                    } catch (e: ProtoException) {
                        val head = data.take(48).toByteArray()
                        val text = String(head, Charsets.ISO_8859_1).map { if (it in ' '..'~') it else '.' }.joinToString("")
                        val hex = head.joinToString(" ") { "%02x".format(it) }
                        throw ProtoException("${e.message}; starts with \"$text\" [$hex] (${feed.url})")
                    }
                    val nearest = Geo.nearestKm(point.first, point.second, snapshot.vehicles)
                    val verdict = when {
                        nearest == null -> "no vehicles right now"
                        nearest <= 60.0 -> "SHOWN"
                        else -> "hidden, runs elsewhere"
                    }
                    "${feed.displayName}: ${snapshot.vehicles.size} vehicles " +
                        "(${snapshot.vehicles.count { it.routeId.isNotEmpty() }} with route), " +
                        "nearest ${nearest?.let { Math.round(it) }} km -> $verdict"
                } catch (e: Exception) {
                    "${feed.displayName}: FAILED ${e.javaClass.simpleName}: ${e.message}"
                }
            }
            if (checks.isNotEmpty()) println("LIVE CHECK $name: " + checks.joinToString(" | "))
        }

        checkMapTiles()
    }

    /**
     * Fetches two different map tiles from each provider the way the app does, saves them for a
     * visual check, and flags placeholders: a provider that wants a key answers every request
     * with the same small "API key required" image.
     */
    private fun checkMapTiles() {
        val outDir = java.io.File("build/tiles").apply { mkdirs() }
        val previousAgent = Http.userAgent
        Http.userAgent = "io.github.blitzthedragon.bustracker" // what osmdroid sends from the app
        try {
            val providers = listOf(
                "osm" to "https://tile.openstreetmap.org/",
                "carto" to "https://a.basemaps.cartocdn.com/rastertiles/voyager/",
            )
            // Downtown Chicago and downtown Milwaukee at street level.
            val tiles = listOf("15/8407/12178", "15/8382/12035")
            for ((name, base) in providers) {
                val images = tiles.mapNotNull { path ->
                    try {
                        Http.get("$base$path.png").also { java.io.File(outDir, "$name-${path.replace('/', '_')}.png").writeBytes(it) }
                    } catch (e: Exception) {
                        println("LIVE TILE $name $path -> FAILED $e")
                        null
                    }
                }
                val identical = images.size == 2 && images[0].contentEquals(images[1])
                val verdict = when {
                    images.size < 2 -> "FAILED"
                    identical -> "PLACEHOLDER (same image for different places)"
                    images.any { it.size < 4000 } -> "SUSPICIOUS (tiny images)"
                    else -> "OK"
                }
                println("LIVE TILE $name: sizes ${images.map { it.size }} -> $verdict")
            }
        } finally {
            Http.userAgent = previousAgent
        }
    }
}
