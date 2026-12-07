package io.github.blitzthedragon.bustracker

import io.github.blitzthedragon.bustracker.data.RealtimeFeed
import io.github.blitzthedragon.bustracker.data.VehicleRecord
import org.osmdroid.util.GeoPoint

/** A vehicle ready to draw: the decoded record plus map position, badge text and colour. */
class Vehicle(
    val key: String,
    val feed: RealtimeFeed,
    val record: VehicleRecord,
    val point: GeoPoint,
    val badge: String,
    val color: Int,
)

sealed class FeedState {
    object Loading : FeedState()
    object NeedsKey : FeedState()
    object SpecialAccess : FeedState()
    data class Live(val vehicles: Int) : FeedState()
    data class Failed(val reason: String) : FeedState()

    /** The feed works, but its nearest vehicle is [km] away, so it serves somewhere else. */
    data class FarAway(val km: Int) : FeedState()
}
