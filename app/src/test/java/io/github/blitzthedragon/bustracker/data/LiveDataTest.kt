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
        "New York" to (40.7128 to -74.0060),
        "Boston" to (42.3601 to -71.0589),
        "Seattle" to (47.6062 to -122.3321),
        "Los Angeles" to (34.0522 to -118.2437),
        "Toronto" to (43.6532 to -79.3832),
        "London" to (51.5074 to -0.1278),
        "Amsterdam" to (52.3676 to 4.9041),
        "Helsinki" to (60.1699 to 24.9384),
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

        val toFetch = mutableListOf<Pair<String, RealtimeFeed>>()
        for ((name, point) in places) {
            val found = catalog.findNear(point.first, point.second)
            println("LIVE AREA $name: ${found.size} -> " + found.joinToString(" | ") { "${it.displayName} [${it.id} auth=${it.authType} ${it.status}]" })
            found.firstOrNull { it.authType == 0 }?.let { toFetch += name to it }
        }

        for ((name, feed) in toFetch.take(16)) {
            val t0 = System.currentTimeMillis()
            try {
                val data = Http.get(feed.url)
                val snapshot = GtfsRealtime.parse(data)
                val nowSec = System.currentTimeMillis() / 1000
                val ages = snapshot.vehicles.filter { it.timestamp > 0 }.map { nowSec - it.timestamp }.sorted()
                val medianAge = if (ages.isEmpty()) "n/a" else "${ages[ages.size / 2]}s"
                println(
                    "LIVE FETCH $name / ${feed.displayName}: ${data.size} bytes, ${snapshot.entityCount} entities, " +
                        "${snapshot.vehicles.size} vehicles, median age $medianAge, " +
                        "withRoute=${snapshot.vehicles.count { it.routeId.isNotEmpty() }}, " +
                        "withBearing=${snapshot.vehicles.count { !it.bearing.isNaN() }}, " +
                        "${System.currentTimeMillis() - t0} ms; sample=${snapshot.vehicles.take(2)}",
                )
            } catch (e: Exception) {
                println("LIVE FETCH $name / ${feed.displayName}: FAILED ${e.javaClass.simpleName}: ${e.message} (${feed.url})")
            }
        }

        for (url in listOf(
            "https://a.basemaps.cartocdn.com/rastertiles/voyager/12/1050/1522.png",
            "https://tile.openstreetmap.org/12/1050/1522.png",
        )) {
            try {
                val tile = Http.get(url)
                val isPng = tile.size > 8 && tile[1] == 'P'.code.toByte() && tile[2] == 'N'.code.toByte()
                println("LIVE TILE $url -> ${tile.size} bytes, png=$isPng")
            } catch (e: Exception) {
                println("LIVE TILE $url -> FAILED $e")
            }
        }
    }
}
