package io.github.blitzthedragon.bustracker.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

class GtfsRealtimeTest {

    /** Tiny protobuf writer for building test feeds. */
    private class Pb {
        private val out = ByteArrayOutputStream()

        fun varint(field: Int, value: Long) = apply { tag(field, 0); raw(value) }
        fun float(field: Int, value: Float) = apply {
            tag(field, 5)
            val bits = java.lang.Float.floatToIntBits(value)
            for (i in 0 until 4) out.write((bits ushr (8 * i)) and 0xFF)
        }
        fun double(field: Int, value: Double) = apply {
            tag(field, 1)
            val bits = java.lang.Double.doubleToLongBits(value)
            for (i in 0 until 8) out.write(((bits ushr (8 * i)) and 0xFFL).toInt())
        }
        fun string(field: Int, value: String) = bytes(field, value.toByteArray())
        fun message(field: Int, value: Pb) = bytes(field, value.toByteArray())
        fun bytes(field: Int, value: ByteArray) = apply { tag(field, 2); raw(value.size.toLong()); out.write(value) }
        fun group(field: Int, inner: Pb) = apply { tag(field, 3); out.write(inner.toByteArray()); tag(field, 4) }

        private fun tag(field: Int, wire: Int) = raw(((field shl 3) or wire).toLong())

        private fun raw(value: Long) {
            var v = value
            while (true) {
                if ((v and 0x7FL.inv()) == 0L) {
                    out.write(v.toInt())
                    return
                }
                out.write(((v and 0x7FL) or 0x80L).toInt())
                v = v ushr 7
            }
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private val now = 1_700_000_000L

    private fun sampleFeed(): ByteArray {
        val header = Pb().string(1, "2.0").varint(2, 0).varint(3, now)
        val position = Pb().float(1, 41.88f).float(2, -87.63f).float(3, 90f).double(4, 12345.0).float(5, 10f)
        val trip = Pb().string(1, "t1").string(2, "08:00:00").string(3, "20240101").string(5, "22").varint(6, 1)
        val descriptor = Pb().string(1, "1234").string(2, "Bus 1234").string(3, "ABC123")
        val vehicle = Pb().message(1, trip).message(2, position).varint(3, 7).varint(4, 2)
            .varint(5, now - 30).varint(6, 1).string(7, "stop9").message(8, descriptor).varint(9, 1)
        val deleted = Pb().string(1, "e2").varint(2, 1).message(4, vehicle)
        val tripUpdateOnly = Pb().string(1, "e3").message(3, Pb().message(1, trip))
        val noPosition = Pb().string(1, "e4").message(4, Pb().message(1, trip))
        val withUnknowns = Pb().string(1, "e5").varint(77, 5).group(99, Pb().varint(1, 3).string(2, "x"))
            .message(5, Pb().string(1, "alert"))
        return Pb()
            .message(1, header)
            .message(2, Pb().string(1, "e1").message(4, vehicle))
            .message(2, deleted)
            .message(2, tripUpdateOnly)
            .message(2, noPosition)
            .message(2, withUnknowns)
            .varint(1000, 42)
            .toByteArray()
    }

    @Test
    fun decodesVehiclePositions() {
        val snapshot = GtfsRealtime.parse(sampleFeed())
        assertEquals(now, snapshot.headerTimestamp)
        assertEquals(5, snapshot.entityCount)
        assertEquals(1, snapshot.vehicles.size)

        val v = snapshot.vehicles.single()
        assertEquals("e1", v.entityId)
        assertEquals("1234", v.vehicleId)
        assertEquals("Bus 1234", v.label)
        assertEquals("ABC123", v.licensePlate)
        assertEquals("22", v.routeId)
        assertEquals("t1", v.tripId)
        assertEquals(1, v.directionId)
        assertEquals(41.88, v.lat, 1e-4)
        assertEquals(-87.63, v.lon, 1e-4)
        assertEquals(90f, v.bearing, 0f)
        assertEquals(10f, v.speed, 0f)
        assertEquals(now - 30, v.timestamp)
        assertEquals("stop9", v.stopId)
        assertEquals(2, v.currentStatus)
        assertEquals(1, v.occupancy)
        assertEquals("1234", v.key)
    }

    @Test
    fun rejectsHtmlAndTruncatedData() {
        try {
            GtfsRealtime.parse("<html>Forbidden</html>".toByteArray())
            fail("HTML should be rejected")
        } catch (expected: ProtoException) {
        }
        val bytes = sampleFeed()
        try {
            GtfsRealtime.parse(bytes.copyOf(bytes.size - 20))
            fail("Truncated data should be rejected")
        } catch (expected: ProtoException) {
        }
    }

    @Test
    fun readsGzippedFeedsSentWithoutHeaders() {
        val zipped = ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(zipped).use { it.write(sampleFeed()) }
        val snapshot = GtfsRealtime.parse(zipped.toByteArray())
        assertEquals(1, snapshot.vehicles.size)
        assertEquals("22", snapshot.vehicles.single().routeId)
    }

    @Test
    fun emptyFeedHasNoVehicles() {
        val snapshot = GtfsRealtime.parse(Pb().message(1, Pb().string(1, "2.0")).toByteArray())
        assertTrue(snapshot.vehicles.isEmpty())
        assertEquals(0, snapshot.entityCount)
    }
}
