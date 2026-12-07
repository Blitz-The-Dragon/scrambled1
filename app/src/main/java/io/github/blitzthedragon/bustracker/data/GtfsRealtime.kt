package io.github.blitzthedragon.bustracker.data

import java.io.IOException
import java.util.zip.GZIPInputStream

class ProtoException(message: String) : Exception(message)

/**
 * Reads the protobuf wire format directly. GTFS-Realtime only needs a handful of fields,
 * so this avoids generated classes and the protobuf runtime.
 */
class ProtoReader private constructor(
    private val buf: ByteArray,
    private var pos: Int,
    private val limit: Int,
) {
    constructor(buf: ByteArray) : this(buf, 0, buf.size)

    val hasMore: Boolean get() = pos < limit

    fun readTag(): Int {
        val tag = readVarint()
        if (tag <= 0L || tag > Int.MAX_VALUE.toLong()) throw ProtoException("bad field tag $tag")
        return tag.toInt()
    }

    fun readVarint(): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            if (pos >= limit) throw ProtoException("truncated varint")
            val b = buf[pos++].toInt()
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        throw ProtoException("malformed varint")
    }

    fun readFixed32(): Int {
        ensure(4)
        val p = pos
        pos += 4
        return (buf[p].toInt() and 0xFF) or
            ((buf[p + 1].toInt() and 0xFF) shl 8) or
            ((buf[p + 2].toInt() and 0xFF) shl 16) or
            ((buf[p + 3].toInt() and 0xFF) shl 24)
    }

    fun readFixed64(): Long {
        val low = readFixed32().toLong() and 0xFFFFFFFFL
        val high = readFixed32().toLong() and 0xFFFFFFFFL
        return low or (high shl 32)
    }

    fun readFloat(): Float = java.lang.Float.intBitsToFloat(readFixed32())

    fun readDouble(): Double = java.lang.Double.longBitsToDouble(readFixed64())

    fun readString(): String {
        val length = readLength()
        val text = String(buf, pos, length, Charsets.UTF_8)
        pos += length
        return text
    }

    fun readMessage(): ProtoReader {
        val length = readLength()
        val sub = ProtoReader(buf, pos, pos + length)
        pos += length
        return sub
    }

    fun skip(wireType: Int) {
        when (wireType) {
            WIRE_VARINT -> readVarint()
            WIRE_FIXED64 -> advance(8)
            WIRE_LENGTH -> advance(readLength())
            WIRE_START_GROUP -> skipGroup()
            WIRE_FIXED32 -> advance(4)
            else -> throw ProtoException("unsupported wire type $wireType")
        }
    }

    private fun skipGroup() {
        while (true) {
            if (!hasMore) throw ProtoException("unterminated group")
            val wireType = readTag() and 7
            if (wireType == WIRE_END_GROUP) return
            skip(wireType)
        }
    }

    private fun readLength(): Int {
        val length = readVarint()
        if (length < 0L || length > (limit - pos).toLong()) throw ProtoException("bad length $length")
        return length.toInt()
    }

    private fun advance(count: Int) {
        ensure(count)
        pos += count
    }

    private fun ensure(count: Int) {
        if (count < 0 || limit - pos < count) throw ProtoException("truncated message")
    }

    companion object {
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LENGTH = 2
        const val WIRE_START_GROUP = 3
        const val WIRE_END_GROUP = 4
        const val WIRE_FIXED32 = 5
    }
}

data class VehicleRecord(
    val entityId: String,
    val vehicleId: String,
    val label: String,
    val licensePlate: String,
    val routeId: String,
    val tripId: String,
    /** 0 or 1, or -1 when the feed doesn't say. */
    val directionId: Int,
    val lat: Double,
    val lon: Double,
    /** Degrees clockwise from north, or NaN. */
    val bearing: Float,
    /** Metres per second, or NaN. */
    val speed: Float,
    /** Seconds since the epoch, or 0. */
    val timestamp: Long,
    val stopId: String,
    /** VehicleStopStatus, or -1. */
    val currentStatus: Int,
    /** OccupancyStatus, or -1. */
    val occupancy: Int,
) {
    /** Stable identity for this vehicle within its feed. */
    val key: String
        get() = vehicleId.ifEmpty { entityId }.ifEmpty { "$lat,$lon" }
}

class FeedSnapshot(
    /** Header timestamp in seconds since the epoch, or 0. */
    val headerTimestamp: Long,
    val vehicles: List<VehicleRecord>,
    val entityCount: Int,
)

/** Decodes the vehicle positions in a GTFS-Realtime FeedMessage. */
object GtfsRealtime {

    private const val VARINT = ProtoReader.WIRE_VARINT
    private const val LENGTH = ProtoReader.WIRE_LENGTH
    private const val FIXED32 = ProtoReader.WIRE_FIXED32
    private const val FIXED64 = ProtoReader.WIRE_FIXED64

    fun parse(data: ByteArray): FeedSnapshot {
        if (data.isEmpty()) throw ProtoException("empty response")
        // Some servers send a gzipped file without saying so in the headers.
        val bytes = if (data.size > 2 && data[0] == 0x1f.toByte() && data[1] == 0x8b.toByte()) {
            try {
                GZIPInputStream(data.inputStream()).use { it.readBytes() }
            } catch (e: IOException) {
                throw ProtoException("corrupt gzip data")
            }
        } else {
            data
        }
        if (bytes.isEmpty()) throw ProtoException("empty response")
        val first = bytes[0].toInt() and 0xFF
        if (first == '<'.code || first == '{'.code || first == '['.code) {
            throw ProtoException("not a GTFS-Realtime feed")
        }
        val reader = ProtoReader(bytes)
        var headerTimestamp = 0L
        var entityCount = 0
        val vehicles = ArrayList<VehicleRecord>()
        while (reader.hasMore) {
            val tag = reader.readTag()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == 1 && wire == LENGTH -> headerTimestamp = parseHeader(reader.readMessage())
                field == 2 && wire == LENGTH -> {
                    entityCount++
                    parseEntity(reader.readMessage())?.let { vehicles.add(it) }
                }
                else -> reader.skip(wire)
            }
        }
        return FeedSnapshot(headerTimestamp, vehicles, entityCount)
    }

    private fun parseHeader(reader: ProtoReader): Long {
        var timestamp = 0L
        while (reader.hasMore) {
            val tag = reader.readTag()
            val field = tag ushr 3
            val wire = tag and 7
            if (field == 3 && wire == VARINT) timestamp = reader.readVarint() else reader.skip(wire)
        }
        return timestamp
    }

    private fun parseEntity(reader: ProtoReader): VehicleRecord? {
        var id = ""
        var deleted = false
        var vehicle: VehicleRecord? = null
        while (reader.hasMore) {
            val tag = reader.readTag()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == 1 && wire == LENGTH -> id = reader.readString()
                field == 2 && wire == VARINT -> deleted = reader.readVarint() != 0L
                field == 4 && wire == LENGTH -> vehicle = parseVehicle(reader.readMessage())
                else -> reader.skip(wire)
            }
        }
        if (deleted) return null
        val found = vehicle ?: return null
        return found.copy(entityId = id)
    }

    private fun parseVehicle(reader: ProtoReader): VehicleRecord? {
        var tripId = ""
        var routeId = ""
        var directionId = -1
        var vehicleId = ""
        var label = ""
        var licensePlate = ""
        var lat = Double.NaN
        var lon = Double.NaN
        var bearing = Float.NaN
        var speed = Float.NaN
        var timestamp = 0L
        var stopId = ""
        var currentStatus = -1
        var occupancy = -1

        while (reader.hasMore) {
            val tag = reader.readTag()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == 1 && wire == LENGTH -> {
                    val trip = reader.readMessage()
                    while (trip.hasMore) {
                        val t = trip.readTag()
                        val f = t ushr 3
                        val w = t and 7
                        when {
                            f == 1 && w == LENGTH -> tripId = trip.readString()
                            f == 5 && w == LENGTH -> routeId = trip.readString()
                            f == 6 && w == VARINT -> directionId = trip.readVarint().toInt()
                            else -> trip.skip(w)
                        }
                    }
                }
                field == 2 && wire == LENGTH -> {
                    val position = reader.readMessage()
                    while (position.hasMore) {
                        val t = position.readTag()
                        val f = t ushr 3
                        val w = t and 7
                        when {
                            f == 1 && w == FIXED32 -> lat = position.readFloat().toDouble()
                            f == 1 && w == FIXED64 -> lat = position.readDouble()
                            f == 2 && w == FIXED32 -> lon = position.readFloat().toDouble()
                            f == 2 && w == FIXED64 -> lon = position.readDouble()
                            f == 3 && w == FIXED32 -> bearing = position.readFloat()
                            f == 5 && w == FIXED32 -> speed = position.readFloat()
                            else -> position.skip(w)
                        }
                    }
                }
                field == 4 && wire == VARINT -> currentStatus = reader.readVarint().toInt()
                field == 5 && wire == VARINT -> timestamp = reader.readVarint()
                field == 7 && wire == LENGTH -> stopId = reader.readString()
                field == 8 && wire == LENGTH -> {
                    val descriptor = reader.readMessage()
                    while (descriptor.hasMore) {
                        val t = descriptor.readTag()
                        val f = t ushr 3
                        val w = t and 7
                        when {
                            f == 1 && w == LENGTH -> vehicleId = descriptor.readString()
                            f == 2 && w == LENGTH -> label = descriptor.readString()
                            f == 3 && w == LENGTH -> licensePlate = descriptor.readString()
                            else -> descriptor.skip(w)
                        }
                    }
                }
                field == 9 && wire == VARINT -> occupancy = reader.readVarint().toInt()
                else -> reader.skip(wire)
            }
        }

        if (lat.isNaN() || lon.isNaN()) return null
        if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) return null
        if (lat == 0.0 && lon == 0.0) return null
        if (!bearing.isNaN() && (bearing < 0f || bearing > 360f)) bearing = ((bearing % 360f) + 360f) % 360f
        if (!speed.isNaN() && (speed < 0f || speed > 100f)) speed = Float.NaN

        return VehicleRecord(
            entityId = "",
            vehicleId = vehicleId,
            label = label,
            licensePlate = licensePlate,
            routeId = routeId,
            tripId = tripId,
            directionId = directionId,
            lat = lat,
            lon = lon,
            bearing = bearing,
            speed = speed,
            timestamp = timestamp,
            stopId = stopId,
            currentStatus = currentStatus,
            occupancy = occupancy,
        )
    }
}
