package io.github.blitzthedragon.bustracker.data

import java.util.Locale

object Format {

    private val COMPASS = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    private val MILES_COUNTRIES = setOf("US", "GB", "LR", "MM")

    /** Eight-point compass direction for a bearing in degrees. */
    fun compass(bearing: Float): String {
        val normalized = ((bearing % 360f) + 360f) % 360f
        return COMPASS[((normalized / 45f) + 0.5f).toInt() % 8]
    }

    fun usesMiles(locale: Locale = Locale.getDefault()): Boolean = locale.country.uppercase() in MILES_COUNTRIES

    fun speed(metresPerSecond: Float, miles: Boolean = usesMiles()): String =
        if (miles) "${Math.round(metresPerSecond * 2.23694f)} mph" else "${Math.round(metresPerSecond * 3.6f)} km/h"

    fun distance(km: Int, miles: Boolean = usesMiles()): String =
        if (miles) "${Math.round(km * 0.621371)} mi" else "$km km"

    /** Short route badge text: "MTA NYCT_B44" -> "B44", "CTA:22" -> "22". */
    fun routeBadge(routeId: String): String {
        var text = routeId.trim()
        if (text.isEmpty()) return ""
        text = text.substringAfterLast(':')
        if (text.length > 4 && text.contains('_')) text = text.substringAfterLast('_')
        if (text.isEmpty()) text = routeId.trim()
        return if (text.length > 5) text.take(4) + "…" else text
    }
}
