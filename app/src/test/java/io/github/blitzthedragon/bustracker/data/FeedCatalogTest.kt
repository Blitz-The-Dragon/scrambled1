package io.github.blitzthedragon.bustracker.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader

class FeedCatalogTest {

    private val header = "id,data_type,entity_type,location.country_code,location.subdivision_name,location.municipality," +
        "provider,is_official,name,note,feed_contact_email,static_reference,urls.direct_download," +
        "urls.authentication_type,urls.authentication_info,urls.api_key_parameter_name,urls.latest,urls.license," +
        "location.bounding_box.minimum_latitude,location.bounding_box.maximum_latitude," +
        "location.bounding_box.minimum_longitude,location.bounding_box.maximum_longitude," +
        "location.bounding_box.extracted_on,status,features,redirect.id,redirect.comment"

    // Minneapolis-area schedule feed, Dallas-area schedule feed and several realtime feeds.
    private val csv = "﻿" + header + "\r\n" +
        "mdb-1,gtfs,,US,Minnesota,Minneapolis,Metro Transit,True,,,,,https://example.com/mt.zip,0,,,,,44.7,45.2,-93.6,-92.9,2025-01-01 00:00:00+00:00,active,,,\r\n" +
        "mdb-2,gtfs_rt,tu|vp,US,Minnesota,Minneapolis,Metro Transit,True,,,,mdb-1,https://example.com/mt-vp.pb,0,,,,,44.7,45.2,-93.6,-92.9,,active,,,\r\n" +
        "mdb-3,gtfs_rt,vp,,,,Metro Transit,,,\"Note with a comma, and\na line break\",,,https://example.com/mt-other.pb,,,,,,,,,,,,,,\r\n" +
        "mdb-4,gtfs_rt,tu,US,Minnesota,Minneapolis,Metro Transit,True,,,,mdb-1,https://example.com/mt-tu.pb,0,,,,,44.7,45.2,-93.6,-92.9,,active,,,\r\n" +
        "mdb-5,gtfs_rt,vp,US,Minnesota,Minneapolis,Old Transit,True,,,,mdb-1,https://example.com/old.pb,0,,,,,,,,,,deprecated,,mdb-2,\r\n" +
        "mdb-6,gtfs,,US,Texas,Dallas,Far Away Bus,True,,,,,https://example.com/dallas.zip,0,,,,,32.5,33.1,-97.1,-96.5,,active,,,\r\n" +
        "mdb-7,gtfs_rt,vp,US,Texas,Dallas,Far Away Bus,True,Vehicles,,,mdb-6,https://example.com/dallas.pb,1,https://example.com/signup,api_key,,,32.5,33.1,-97.1,-96.5,,active,,,\r\n" +
        "mdb-8,gtfs_rt,vp,US,,,Two City Coaches,True,,,,mdb-1|mdb-6,http://example.com/coaches.pb,0,,,,,,,,,,,,,\r\n" +
        // A feed with a stray stop on another continent, so its box spans half the planet.
        "mdb-20,gtfs,,AU,New South Wales,Sydney,Faraway Rail,True,,,,,https://example.com/au.zip,0,,,,,-34.0,31.0,-100.0,151.0,,active,,,\r\n" +
        "mdb-21,gtfs_rt,vp,AU,New South Wales,Sydney,Faraway Rail,True,,,,mdb-20,https://example.com/au-vp.pb,2,https://example.com/au-signup,apikey,,,-34.0,31.0,-100.0,151.0,,active,,,\r\n" +
        // Foreign feeds whose boxes happen to cover Minneapolis: one needs a key, one is open.
        "mdb-31,gtfs_rt,vp,SE,,,Nordic Bus,True,,,,,https://example.com/se-vp.pb,1,https://example.com/se,key,,,44.0,46.0,-94.0,-92.0,,active,,,\r\n" +
        "mdb-32,gtfs_rt,vp,CA,,,Border Coaches,True,,,,,https://example.com/ca-vp.pb,0,,,,,44.5,45.5,-94.0,-92.5,,active,,,\r\n" +
        // An open national feed whose box is stretched by a stray stop (like the Dutch aggregate).
        "mdb-40,gtfs_rt,vp,AT,,,Lowlands Aggregate,True,,,,,https://example.com/nl-vp.pb,0,,,,,13.3,55.7,-0.13,21.05,,active,,,\r\n"

    private val catalog = FeedCatalog.parse(StringReader(csv))

    @Test
    fun keepsOnlyLiveVehicleFeeds() {
        assertEquals(
            setOf("mdb-2", "mdb-3", "mdb-7", "mdb-8", "mdb-21", "mdb-31", "mdb-32", "mdb-40"),
            catalog.realtimeFeeds.map { it.id }.toSet(),
        )
        assertEquals(3, catalog.staticFeedCount)
    }

    @Test
    fun ignoresHugeBoxesAndForeignKeyedFeeds() {
        // Houston: only the continent-spanning Australian box covers it, and that feed needs a key.
        assertTrue(catalog.findNear(29.7604, -95.3698).isEmpty())
        assertTrue(catalog.findNear(29.7604, -95.3698, countryHint = "US").isEmpty())
        // Minneapolis: the local schedule feeds are American, so the Swedish keyed feed is dropped.
        // The open Canadian one stays; the app checks its vehicles are actually nearby.
        val found = catalog.findNear(44.9778, -93.2650).map { it.id }
        assertTrue("mdb-31" !in found)
        assertTrue("mdb-32" in found)
    }

    @Test
    fun openOnlySkipsFeedsThatNeedKeys() {
        // Dallas: the open two-city feed stays, the local feed that needs a key is dropped.
        assertEquals(listOf("mdb-8"), catalog.findNear(32.7767, -96.7970, openOnly = true).map { it.id })
    }

    @Test
    fun bundledFeedsMergeWithTheCatalog() {
        val bundled = FeedCatalog.parse(
            StringReader(
                "id,data_type,entity_type,provider,urls.direct_download,urls.authentication_type," +
                    "location.bounding_box.minimum_latitude,location.bounding_box.maximum_latitude," +
                    "location.bounding_box.minimum_longitude,location.bounding_box.maximum_longitude,status\n" +
                    "tl:f-dp3-pace~rt,gtfs_rt,vp,Pace Suburban Bus,https://tmweb.pacebus.com/vp.pb,0,41.2,42.5,-88.5,-87.5,active\n" +
                    // Same URL as a catalog feed: the catalog's entry wins.
                    "tl:f-dup~rt,gtfs_rt,vp,Duplicate,https://example.com/mt-vp.pb,0,44.7,45.2,-93.6,-92.9,active\n",
            ),
        )
        val merged = catalog + bundled.filter { it.id.startsWith("tl:") }
        assertEquals(listOf("tl:f-dp3-pace~rt"), merged.findNear(41.8781, -87.6298, openOnly = true).map { it.id })
        val minneapolis = merged.findNear(44.9778, -93.2650, openOnly = true).map { it.id }
        assertTrue("mdb-2" in minneapolis)
        assertTrue("tl:f-dup~rt" !in minneapolis)
    }

    @Test
    fun keepsOpenFeedsWithStretchedBoxes() {
        // The app verifies open feeds against real positions, so a stretched box is no reason to drop one.
        assertEquals(listOf("mdb-40"), catalog.findNear(52.3676, 4.9041, countryHint = "NL").map { it.id })
    }

    @Test
    fun keepsKeyedFeedsWithStretchedBoxesWhenTheCountryIsConfirmed() {
        // Sydney's own keyed feed has a box stretched across the Pacific; the phone's
        // geocoder confirming the country is enough to keep it.
        assertTrue(catalog.findNear(-33.0, 150.5).isEmpty())
        assertEquals(listOf("mdb-21"), catalog.findNear(-33.0, 150.5, countryHint = "AU").map { it.id })
    }

    @Test
    fun countryHintDecidesForKeyedFeeds() {
        assertTrue(catalog.findNear(44.9778, -93.2650, countryHint = "se").any { it.id == "mdb-31" })
        assertTrue(catalog.findNear(44.9778, -93.2650, countryHint = "us").none { it.id == "mdb-31" })
    }

    @Test
    fun measuresDistances() {
        assertEquals(131.0, Geo.distanceKm(41.8781, -87.6298, 43.0389, -87.9065), 2.0)
        assertTrue(BoundingBox(44.7, 45.2, -93.6, -92.9).isPlausible)
        assertTrue(!BoundingBox(-34.0, 31.0, -100.0, 151.0).isPlausible)
        assertEquals("81 mi", Format.distance(130, miles = true))
        assertEquals("130 km", Format.distance(130, miles = false))
    }

    @Test
    fun findsFeedsAroundMinneapolis() {
        val found = catalog.findNear(44.9778, -93.2650).map { it.id }
        assertEquals(setOf("mdb-2", "mdb-3", "mdb-8", "mdb-32"), found.toSet())
    }

    @Test
    fun findsFeedsAroundDallasWithOpenFeedsFirst() {
        val found = catalog.findNear(32.7767, -96.7970).map { it.id }
        assertEquals(listOf("mdb-8", "mdb-7"), found)
    }

    @Test
    fun marginReachesJustOutsideTheBox() {
        // About 5 km north of the Minneapolis box.
        assertTrue(catalog.findNear(45.245, -93.2).any { it.id == "mdb-2" })
        assertTrue(catalog.findNear(46.5, -93.2).isEmpty())
    }

    @Test
    fun findsNothingFarAway() {
        assertTrue(catalog.findNear(-33.8688, 151.2093).isEmpty())
    }

    @Test
    fun buildsKeyedRequests() {
        val dallas = catalog.realtimeFeeds.first { it.id == "mdb-7" }
        assertTrue(dallas.needsApiKey)
        assertEquals("Far Away Bus · Vehicles", dallas.displayName)
        assertEquals("https://example.com/dallas.pb?api_key=abc+123", dallas.request("abc 123").url)
        assertEquals("https://example.com/dallas.pb", dallas.request(null).url)

        val header = dallas.copy(authType = 2, apiKeyParameter = "x-api-key")
        assertEquals("k1", header.request("k1").headers["x-api-key"])
        assertTrue(header.request("k1").headers["Accept"].orEmpty().startsWith("application/x-protobuf"))

        val placeholder = dallas.copy(url = "https://example.com/vp?api_key=YOUR_KEY&format=pb")
        assertEquals("https://example.com/vp?api_key=k2&format=pb", placeholder.request("k2").url)

        val debug = dallas.copy(authType = 0, url = "https://kttracker.com/gtfsrt/vehicles?debug")
        assertEquals("https://kttracker.com/gtfsrt/vehicles", debug.request(null).url)
        val debugAndMore = dallas.copy(authType = 0, url = "https://x.org/vp?agency=3&debug=true")
        assertEquals("https://x.org/vp?agency=3", debugAndMore.request(null).url)
    }

    @Test
    fun formatsBadgesAndDirections() {
        assertEquals("B44", Format.routeBadge("MTA NYCT_B44"))
        assertEquals("22", Format.routeBadge("CTA:22"))
        assertEquals("Blue…", Format.routeBadge("Blue Line"))
        assertEquals("", Format.routeBadge(""))
        assertEquals("N", Format.compass(0f))
        assertEquals("NE", Format.compass(44f))
        assertEquals("N", Format.compass(359f))
        assertEquals("W", Format.compass(-90f))
        assertEquals("18 mph", Format.speed(8f, miles = true))
        assertEquals("29 km/h", Format.speed(8f, miles = false))
    }
}
