package io.github.blitzthedragon.bustracker.data

import java.io.Reader
import java.net.URLEncoder
import kotlin.math.cos
import kotlin.math.max

data class BoundingBox(
    val minLat: Double,
    val maxLat: Double,
    val minLon: Double,
    val maxLon: Double,
) {
    val isValid: Boolean
        get() = minLat <= maxLat && minLon <= maxLon &&
            minLat >= -90.0 && maxLat <= 90.0 && minLon >= -180.0 && maxLon <= 180.0

    /** Rough size in square degrees, used to list local feeds ahead of regional ones. */
    val area: Double
        get() = (maxLat - minLat) * (maxLon - minLon)

    val diagonalKm: Double
        get() = Geo.distanceKm(minLat, minLon, maxLat, maxLon)

    /**
     * Some feeds contain a stray stop on the wrong continent, which stretches their box
     * across half the planet. Boxes that big say nothing useful about where a feed runs.
     */
    val isPlausible: Boolean
        get() = maxLon - minLon <= MAX_LON_SPAN && diagonalKm <= MAX_DIAGONAL_KM

    /** True when the point is inside the box grown by [marginKm] on every side. */
    fun contains(lat: Double, lon: Double, marginKm: Double = 0.0): Boolean {
        val dLat = marginKm / KM_PER_DEGREE
        val dLon = marginKm / (KM_PER_DEGREE * max(cos(Math.toRadians(lat)), 0.05))
        return lat >= minLat - dLat && lat <= maxLat + dLat &&
            lon >= minLon - dLon && lon <= maxLon + dLon
    }

    private companion object {
        const val KM_PER_DEGREE = 111.0
        const val MAX_LON_SPAN = 60.0
        const val MAX_DIAGONAL_KM = 4000.0
    }
}

data class FeedRequest(val url: String, val headers: Map<String, String>)

/** A GTFS-Realtime feed from the Mobility Database that publishes vehicle positions. */
data class RealtimeFeed(
    val id: String,
    val provider: String,
    val name: String,
    val url: String,
    /** 0 = open, 1 = API key in the URL, 2 = API key in a header, 3 = other sign-up. */
    val authType: Int,
    val authInfoUrl: String,
    val apiKeyParameter: String,
    val staticRefs: List<String>,
    val bbox: BoundingBox?,
    val status: String,
    val municipality: String,
    val subdivision: String,
    val countryCode: String,
    val licenseUrl: String,
) {
    val displayName: String
        get() = when {
            name.isBlank() -> provider.ifBlank { id }
            provider.isBlank() -> name
            provider.contains(name, ignoreCase = true) -> provider
            else -> "$provider · $name"
        }

    /** The feed needs a key that can be pasted into the app. */
    val needsApiKey: Boolean get() = authType == 1 || authType == 2

    /** The feed needs some other kind of access the app can't set up. */
    val needsSpecialAccess: Boolean get() = authType >= 3

    fun request(apiKey: String?): FeedRequest {
        val url = withoutDebugFlag(this.url)
        val key = apiKey?.trim().orEmpty()
        if (key.isEmpty() || apiKeyParameter.isBlank()) return FeedRequest(url, PROTOBUF_HEADERS)
        return when (authType) {
            1 -> {
                val encodedKey = URLEncoder.encode(key, "UTF-8")
                val existing = Regex("([?&]" + Regex.escape(apiKeyParameter) + "=)[^&#]*")
                val withKey = if (existing.containsMatchIn(url)) {
                    existing.replace(url) { it.groupValues[1] + encodedKey }
                } else {
                    val separator = if (url.contains('?')) "&" else "?"
                    url + separator + URLEncoder.encode(apiKeyParameter, "UTF-8") + "=" + encodedKey
                }
                FeedRequest(withKey, PROTOBUF_HEADERS)
            }
            2 -> FeedRequest(url, PROTOBUF_HEADERS + (apiKeyParameter to key))
            else -> FeedRequest(url, PROTOBUF_HEADERS)
        }
    }

    private companion object {
        /** Some servers return a human-readable version unless asked for protobuf. */
        val PROTOBUF_HEADERS = mapOf(
            "Accept" to "application/x-protobuf, application/x-google-protobuf, application/octet-stream;q=0.9, */*;q=0.8",
        )

        /** A few catalog URLs end in "?debug", which switches the server to a text format. */
        fun withoutDebugFlag(url: String): String {
            val queryStart = url.indexOf('?')
            if (queryStart < 0) return url
            val params = url.substring(queryStart + 1).split('&').filter {
                it.isNotEmpty() && !it.substringBefore('=').equals("debug", ignoreCase = true)
            }
            val base = url.substring(0, queryStart)
            return if (params.isEmpty()) base else base + "?" + params.joinToString("&")
        }
    }
}

/**
 * The Mobility Database catalog (feeds_v2.csv), reduced to what the app needs:
 * realtime vehicle-position feeds, plus the bounding boxes of the schedule feeds
 * they belong to so they can be matched to a location.
 */
class FeedCatalog private constructor(
    val realtimeFeeds: List<RealtimeFeed>,
    private val staticFeeds: Map<String, StaticFeed>,
) {
    private class StaticFeed(val id: String, val provider: String, val country: String, val bbox: BoundingBox?)

    val staticFeedCount: Int get() = staticFeeds.size

    /** Both catalogs together; where they list the same feed URL, this one's entry wins. */
    operator fun plus(other: FeedCatalog): FeedCatalog =
        FeedCatalog(realtimeFeeds + other.realtimeFeeds, other.staticFeeds + staticFeeds)

    fun filter(predicate: (RealtimeFeed) -> Boolean): FeedCatalog =
        FeedCatalog(realtimeFeeds.filter(predicate), staticFeeds)

    /**
     * Realtime vehicle feeds that may serve the given point, most local and easiest to use
     * first. Pass the point's country code as [countryHint] when it is known.
     *
     * Catalog service areas are sometimes stretched by a stray stop on another continent, so
     * matching is deliberately generous for open feeds: the app checks their real vehicle
     * positions and hides any that run elsewhere. Feeds that need a key can't be checked that
     * way, so they must have a sensible-sized area covering the point and be in the right country.
     */
    fun findNear(
        lat: Double,
        lon: Double,
        countryHint: String? = null,
        openOnly: Boolean = false,
        marginKm: Double = DEFAULT_MARGIN_KM,
        limit: Int = MAX_FEEDS,
    ): List<RealtimeFeed> {
        fun covers(box: BoundingBox?) = box != null && box.contains(lat, lon, marginKm)

        val nearbyStatic = staticFeeds.values.filter { covers(it.bbox) }
        val nearbyProviders = nearbyStatic.mapNotNullTo(HashSet()) { normalize(it.provider).ifEmpty { null } }
        val hint = countryHint?.trim()?.uppercase().orEmpty()
        val countries = if (hint.isNotEmpty()) setOf(hint) else localCountries(nearbyStatic)

        val matches = realtimeFeeds.filter { feed ->
            if (openOnly && feed.authType != 0) return@filter false
            val boxes = boxesOf(feed)
            val servesArea = boxes.any { covers(it) } ||
                (boxes.isEmpty() && feed.staticRefs.isEmpty() && normalize(feed.provider) in nearbyProviders)
            val foreign = countries.isNotEmpty() && feed.countryCode.isNotEmpty() && feed.countryCode !in countries
            val doubtful = boxes.isNotEmpty() && boxes.none { it.isPlausible && covers(it) }
            val confirmedCountry = hint.isNotEmpty() && feed.countryCode == hint
            servesArea && (feed.authType == 0 || (!foreign && (!doubtful || confirmedCountry)))
        }

        return matches
            .distinctBy { normalizeUrl(it.url) }
            .sortedWith(
                compareBy<RealtimeFeed>(
                    { if (it.status == "inactive") 1 else 0 },
                    { sizeClass(it) },
                    { if (it.authType == 0) 0 else 1 },
                    { coverageArea(it) },
                ),
            )
            .take(limit)
    }

    /** The feed's own service area plus those of the schedule feeds it belongs to. */
    private fun boxesOf(feed: RealtimeFeed): List<BoundingBox> =
        listOfNotNull(feed.bbox) + feed.staticRefs.mapNotNull { staticFeeds[it]?.bbox }

    /** 0 = local, 1 = regional or unknown, 2 = huge or doubtful service area. */
    private fun sizeClass(feed: RealtimeFeed): Int {
        val boxes = boxesOf(feed)
        if (boxes.isEmpty()) return 1
        val smallest = boxes.filter { it.isPlausible }.minOfOrNull { it.diagonalKm } ?: return 2
        return when {
            smallest <= LOCAL_KM -> 0
            smallest <= REGIONAL_KM -> 1
            else -> 2
        }
    }

    /**
     * Countries of the most local schedule feeds around the point. National aggregates with
     * international stops reach into neighbouring countries; this keeps their realtime feeds
     * from showing up abroad.
     */
    private fun localCountries(nearby: List<StaticFeed>): Set<String> {
        for (limitKm in LOCAL_BOX_TIERS_KM) {
            val countries = nearby
                .filter { feed -> feed.bbox?.let { it.diagonalKm <= limitKm } == true }
                .mapNotNullTo(HashSet()) { it.country.ifEmpty { null } }
            if (countries.isNotEmpty()) return countries
        }
        return emptySet()
    }

    private fun coverageArea(feed: RealtimeFeed): Double {
        val own = feed.bbox?.area
        val referenced = feed.staticRefs.mapNotNull { staticFeeds[it]?.bbox?.area }.minOrNull()
        return listOfNotNull(own, referenced).minOrNull() ?: Double.MAX_VALUE
    }

    companion object {
        const val CATALOG_URL = "https://files.mobilitydatabase.org/feeds_v2.csv"
        const val DEFAULT_MARGIN_KM = 10.0
        const val MAX_FEEDS = 12
        private val LOCAL_BOX_TIERS_KM = doubleArrayOf(300.0, 1000.0)
        private const val LOCAL_KM = 300.0
        private const val REGIONAL_KM = 1500.0

        fun parse(reader: Reader): FeedCatalog {
            var columns: Map<String, Int>? = null
            val realtime = ArrayList<RealtimeFeed>()
            val statics = HashMap<String, StaticFeed>()

            Csv.read(reader) { row ->
                val cols = columns
                if (cols == null) {
                    columns = row.withIndex().associate { (i, name) -> name.trim().removePrefix("﻿") to i }
                    return@read
                }

                fun get(name: String): String = cols[name]?.let { row.getOrNull(it) }?.trim().orEmpty()

                fun bbox(): BoundingBox? {
                    val minLat = get("location.bounding_box.minimum_latitude").toDoubleOrNull() ?: return null
                    val maxLat = get("location.bounding_box.maximum_latitude").toDoubleOrNull() ?: return null
                    val minLon = get("location.bounding_box.minimum_longitude").toDoubleOrNull() ?: return null
                    val maxLon = get("location.bounding_box.maximum_longitude").toDoubleOrNull() ?: return null
                    return BoundingBox(minLat, maxLat, minLon, maxLon).takeIf { it.isValid }
                }

                val id = get("id").ifEmpty { get("mdb_source_id") }
                if (id.isEmpty()) return@read

                when (get("data_type").lowercase()) {
                    "gtfs" -> {
                        statics[id] = StaticFeed(id, get("provider"), get("location.country_code").uppercase(), bbox())
                    }

                    "gtfs_rt", "gtfs-rt" -> {
                        val entityTypes = get("entity_type").lowercase().split('|', ',', ' ').map { it.trim() }
                        if ("vp" !in entityTypes) return@read
                        val status = get("status").lowercase()
                        if (status == "deprecated") return@read
                        val url = get("urls.direct_download").ifEmpty { get("urls.direct_download_url") }
                        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
                            return@read
                        }
                        realtime += RealtimeFeed(
                            id = id,
                            provider = get("provider"),
                            name = get("name"),
                            url = url,
                            authType = get("urls.authentication_type").toDoubleOrNull()?.toInt() ?: 0,
                            authInfoUrl = get("urls.authentication_info").ifEmpty { get("urls.authentication_info_url") },
                            apiKeyParameter = get("urls.api_key_parameter_name"),
                            staticRefs = get("static_reference").split('|').map { it.trim() }.filter { it.isNotEmpty() },
                            bbox = bbox(),
                            status = status,
                            municipality = get("location.municipality"),
                            subdivision = get("location.subdivision_name"),
                            countryCode = get("location.country_code").uppercase(),
                            licenseUrl = get("urls.license").ifEmpty { get("urls.license_url") },
                        )
                    }
                }
            }
            return FeedCatalog(realtime, statics)
        }

        private fun normalize(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

        private fun normalizeUrl(url: String): String =
            url.trim().lowercase().removePrefix("https://").removePrefix("http://").trimEnd('/')
    }
}
