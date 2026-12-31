package com.prdpchinna.speedometer.roadlimit.builder.model

/**
 * Specification of a single Geofabrik `.osm.pbf` sub-extract.
 *
 * @property id Stable short identifier (e.g. `us-california`, `europe-great-britain`, `asia-india`).
 * @property regionGroup Manifest region group (`us`, `canada`, `europe`, `oceania`, `india`).
 * @property geofabrikPath Path relative to `https://download.geofabrik.de/` without `-latest.osm.pbf`.
 * @property countryCode Primary ISO 3166-1 alpha-2 country code for sign style and bare-number audit.
 * @property displayName Human-readable label for audit reports and logs.
 */
data class ExtractSpec(
    val id: String,
    val regionGroup: String,
    val geofabrikPath: String,
    val countryCode: String,
    val displayName: String
) {
    val signStyle: RoadSignStyle get() = RoadSignRegions.signStyleForCountry(countryCode)
    val usesMilesPerHour: Boolean get() = RoadSignRegions.usesMilesPerHour(countryCode)
    val pbfUrl: String get() = "$GEOFABRIK_BASE_URL/$geofabrikPath-latest.osm.pbf"
    val md5Url: String get() = "$GEOFABRIK_BASE_URL/$geofabrikPath-latest.osm.pbf.md5"

    companion object {
        const val GEOFABRIK_BASE_URL = "https://download.geofabrik.de"
    }
}

data class RegionGroupMeta(
    val id: String,
    val displayName: String
)

/**
 * Geofabrik extracts grouped by region for local and parallel builds.
 */
object RegionCatalog {

    val REGION_GROUPS: Map<String, RegionGroupMeta> = listOf(
        RegionGroupMeta("us", "United States"),
        RegionGroupMeta("canada", "Canada"),
        RegionGroupMeta("europe", "Europe"),
        RegionGroupMeta("oceania", "Australia & New Zealand"),
        RegionGroupMeta("india", "India")
    ).associateBy { it.id }

    private val US_STATES = listOf(
        "alabama" to "Alabama",
        "alaska" to "Alaska",
        "arizona" to "Arizona",
        "arkansas" to "Arkansas",
        "california" to "California",
        "colorado" to "Colorado",
        "connecticut" to "Connecticut",
        "delaware" to "Delaware",
        "district-of-columbia" to "District of Columbia",
        "florida" to "Florida",
        "georgia" to "Georgia",
        "hawaii" to "Hawaii",
        "idaho" to "Idaho",
        "illinois" to "Illinois",
        "indiana" to "Indiana",
        "iowa" to "Iowa",
        "kansas" to "Kansas",
        "kentucky" to "Kentucky",
        "louisiana" to "Louisiana",
        "maine" to "Maine",
        "maryland" to "Maryland",
        "massachusetts" to "Massachusetts",
        "michigan" to "Michigan",
        "minnesota" to "Minnesota",
        "mississippi" to "Mississippi",
        "missouri" to "Missouri",
        "montana" to "Montana",
        "nebraska" to "Nebraska",
        "nevada" to "Nevada",
        "new-hampshire" to "New Hampshire",
        "new-jersey" to "New Jersey",
        "new-mexico" to "New Mexico",
        "new-york" to "New York",
        "north-carolina" to "North Carolina",
        "north-dakota" to "North Dakota",
        "ohio" to "Ohio",
        "oklahoma" to "Oklahoma",
        "oregon" to "Oregon",
        "pennsylvania" to "Pennsylvania",
        "puerto-rico" to "Puerto Rico",
        "rhode-island" to "Rhode Island",
        "south-carolina" to "South Carolina",
        "south-dakota" to "South Dakota",
        "tennessee" to "Tennessee",
        "texas" to "Texas",
        "utah" to "Utah",
        "vermont" to "Vermont",
        "virginia" to "Virginia",
        "washington" to "Washington",
        "west-virginia" to "West Virginia",
        "wisconsin" to "Wisconsin",
        "wyoming" to "Wyoming"
    ).map { (slug, name) ->
        val country = if (slug == "puerto-rico") "PR" else "US"
        ExtractSpec(
            id = "us-$slug",
            regionGroup = "us",
            geofabrikPath = "north-america/us/$slug",
            countryCode = country,
            displayName = "US - $name"
        )
    }

    private val CANADA_PROVINCES = listOf(
        "alberta" to "Alberta",
        "british-columbia" to "British Columbia",
        "manitoba" to "Manitoba",
        "new-brunswick" to "New Brunswick",
        "newfoundland-and-labrador" to "Newfoundland and Labrador",
        "northwest-territories" to "Northwest Territories",
        "nova-scotia" to "Nova Scotia",
        "nunavut" to "Nunavut",
        "ontario" to "Ontario",
        "prince-edward-island" to "Prince Edward Island",
        "quebec" to "Quebec",
        "saskatchewan" to "Saskatchewan",
        "yukon" to "Yukon"
    ).map { (slug, name) ->
        ExtractSpec(
            id = "canada-$slug",
            regionGroup = "canada",
            geofabrikPath = "north-america/canada/$slug",
            countryCode = "CA",
            displayName = "Canada - $name"
        )
    }

    private val EUROPE_EXTRACTS = listOf(
        Triple("albania", "AL", "Albania"),
        Triple("andorra", "AD", "Andorra"),
        Triple("austria", "AT", "Austria"),
        Triple("azores", "PT", "Azores"),
        Triple("belarus", "BY", "Belarus"),
        Triple("belgium", "BE", "Belgium"),
        Triple("bosnia-herzegovina", "BA", "Bosnia and Herzegovina"),
        Triple("bulgaria", "BG", "Bulgaria"),
        Triple("croatia", "HR", "Croatia"),
        Triple("cyprus", "CY", "Cyprus"),
        Triple("czech-republic", "CZ", "Czech Republic"),
        Triple("denmark", "DK", "Denmark"),
        Triple("estonia", "EE", "Estonia"),
        Triple("faroe-islands", "FO", "Faroe Islands"),
        Triple("finland", "FI", "Finland"),
        Triple("france", "FR", "France"),
        Triple("germany", "DE", "Germany"),
        Triple("great-britain", "GB", "Great Britain"),
        Triple("greece", "GR", "Greece"),
        Triple("guernsey-jersey", "GG", "Guernsey & Jersey"),
        Triple("hungary", "HU", "Hungary"),
        Triple("iceland", "IS", "Iceland"),
        // Note: Geofabrik publishes Ireland (km/h) and Northern Ireland (mph) in one combined
        // extract. Explicit "mph" tags in Northern Ireland still parse accurately as MPH; only
        // un-united bare numeric maxspeed tags in NI are not quarantined under IE (known v1
        // extract-level country limitation until country-polygon border lookup is added).
        Triple("ireland-and-northern-ireland", "IE", "Ireland & Northern Ireland"),
        Triple("isle-of-man", "IM", "Isle of Man"),
        Triple("italy", "IT", "Italy"),
        Triple("kosovo", "XK", "Kosovo"),
        Triple("latvia", "LV", "Latvia"),
        Triple("liechtenstein", "LI", "Liechtenstein"),
        Triple("lithuania", "LT", "Lithuania"),
        Triple("luxembourg", "LU", "Luxembourg"),
        Triple("macedonia", "MK", "North Macedonia"),
        Triple("malta", "MT", "Malta"),
        Triple("moldova", "MD", "Moldova"),
        Triple("monaco", "MC", "Monaco"),
        Triple("montenegro", "ME", "Montenegro"),
        Triple("netherlands", "NL", "Netherlands"),
        Triple("norway", "NO", "Norway"),
        Triple("poland", "PL", "Poland"),
        Triple("portugal", "PT", "Portugal"),
        Triple("romania", "RO", "Romania"),
        Triple("serbia", "RS", "Serbia"),
        Triple("slovakia", "SK", "Slovakia"),
        Triple("slovenia", "SI", "Slovenia"),
        Triple("spain", "ES", "Spain"),
        Triple("sweden", "SE", "Sweden"),
        Triple("switzerland", "CH", "Switzerland"),
        Triple("ukraine", "UA", "Ukraine")
    ).map { (slug, cc, name) ->
        ExtractSpec(
            id = "europe-$slug",
            regionGroup = "europe",
            geofabrikPath = "europe/$slug",
            countryCode = cc,
            displayName = "Europe - $name"
        )
    }

    private val OCEANIA_EXTRACTS = listOf(
        ExtractSpec(
            id = "oceania-australia",
            regionGroup = "oceania",
            geofabrikPath = "australia-oceania/australia",
            countryCode = "AU",
            displayName = "Australia"
        ),
        ExtractSpec(
            id = "oceania-new-zealand",
            regionGroup = "oceania",
            geofabrikPath = "australia-oceania/new-zealand",
            countryCode = "NZ",
            displayName = "New Zealand"
        )
    )

    private val INDIA_EXTRACTS = listOf(
        ExtractSpec(
            id = "asia-india",
            regionGroup = "india",
            geofabrikPath = "asia/india",
            countryCode = "IN",
            displayName = "India"
        )
    )

    val ALL_LAUNCH_EXTRACTS: List<ExtractSpec> =
        US_STATES + CANADA_PROVINCES + EUROPE_EXTRACTS + OCEANIA_EXTRACTS + INDIA_EXTRACTS

    private val BY_ID: Map<String, ExtractSpec> = ALL_LAUNCH_EXTRACTS.associateBy { it.id }

    private val PHASE0_SPIKE_IDS = listOf(
        "us-california",
        "us-texas",
        "us-new-york",
        "europe-great-britain",
        "oceania-australia",
        "asia-india"
    )

    fun findById(id: String): ExtractSpec? = BY_ID[id.trim().lowercase()]

    fun resolvePreset(preset: String): List<ExtractSpec> = when (preset.trim().lowercase()) {
        "launch-all", "all" -> ALL_LAUNCH_EXTRACTS
        "phase0-spike", "spike" -> PHASE0_SPIKE_IDS.map { BY_ID.getValue(it) }
        "us" -> US_STATES
        "canada" -> CANADA_PROVINCES
        "north-america" -> US_STATES + CANADA_PROVINCES
        "europe" -> EUROPE_EXTRACTS
        "oceania", "australia-oceania" -> OCEANIA_EXTRACTS
        "india" -> INDIA_EXTRACTS
        else -> throw IllegalArgumentException(
            "Unknown preset '$preset'. Valid presets: launch-all, phase0-spike, us, canada, north-america, europe, oceania, india."
        )
    }

    fun groupDisplayName(regionGroup: String): String =
        REGION_GROUPS[regionGroup]?.displayName ?: regionGroup
}
