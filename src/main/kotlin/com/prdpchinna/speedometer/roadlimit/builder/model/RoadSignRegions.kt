package com.prdpchinna.speedometer.roadlimit.builder.model

import java.util.Locale

/**
 * Country-level road speed unit and sign-style classification.
 */
object RoadSignRegions {

    /**
     * ISO 3166-1 alpha-2 regions signing road speed limits in miles per hour.
     */
    private val MPH_REGIONS = setOf(
        // United States and its territories
        "US", "AS", "GU", "MP", "PR", "VI",
        // United Kingdom, Crown dependencies and British Overseas Territories
        "GB", "GG", "IM", "JE",
        "AI", "FK", "IO", "KY", "MS", "SH", "TC", "VG",
        // Other countries
        "AG", "BS", "BZ", "DM", "FM", "GD", "KN", "LC", "MH", "PW", "VC"
    )

    /**
     * ISO 3166-1 alpha-2 regions using rectangular MUTCD-style speed limit signs.
     * Note: Canada signs in km/h with rectangular MUTCD signs; UK signs in mph with circular
     * Vienna-style signs; Australia, New Zealand, EU, and India use circular Vienna-style signs.
     */
    private val MUTCD_RECTANGLE_REGIONS = setOf(
        "US", "CA", "AS", "GU", "MP", "PR", "VI"
    )

    fun usesMilesPerHour(countryCode: String): Boolean =
        countryCode.trim().uppercase(Locale.ROOT) in MPH_REGIONS

    fun signStyleForCountry(countryCode: String): RoadSignStyle =
        if (countryCode.trim().uppercase(Locale.ROOT) in MUTCD_RECTANGLE_REGIONS) {
            RoadSignStyle.MUTCD_RECTANGLE
        } else {
            RoadSignStyle.VIENNA_CIRCLE
        }
}
