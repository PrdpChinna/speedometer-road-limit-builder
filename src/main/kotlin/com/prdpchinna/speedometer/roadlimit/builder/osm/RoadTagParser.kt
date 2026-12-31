package com.prdpchinna.speedometer.roadlimit.builder.osm

import com.prdpchinna.speedometer.roadlimit.builder.model.BareNumberPolicy
import com.prdpchinna.speedometer.roadlimit.builder.model.EncodedSpeedLimit
import com.prdpchinna.speedometer.roadlimit.builder.model.HighwayClass
import com.prdpchinna.speedometer.roadlimit.builder.model.OnewayMode
import com.prdpchinna.speedometer.roadlimit.builder.model.RoadSignRegions
import com.prdpchinna.speedometer.roadlimit.builder.model.RoadSignStyle
import com.prdpchinna.speedometer.roadlimit.builder.model.SlimRoadRecord
import com.prdpchinna.speedometer.roadlimit.builder.model.SpeedLimitUnit
import java.util.Locale

enum class WayExclusionReason {
    NOT_DRIVABLE_HIGHWAY,
    RESTRICTED_ACCESS,
    FERRY_ROUTE
}

/**
 * Audit hit emitted whenever an OSM way in an mph country (e.g. US, GB) uses a bare numeric
 * `maxspeed` tag without an explicit unit suffix (e.g. `maxspeed=55`).
 */
data class BareNumberHit(
    val tagKey: String,
    val rawValue: String,
    val highwayClass: HighwayClass,
    val quarantined: Boolean
)

data class ParsedRoadTags(
    val highwayClass: HighwayClass,
    val onewayMode: OnewayMode,
    val signStyle: RoadSignStyle,
    val forwardLimit: EncodedSpeedLimit,
    val backwardLimit: EncodedSpeedLimit,
    val layer: Int,
    val isBridge: Boolean,
    val isTunnel: Boolean,
    val bareNumberHits: List<BareNumberHit>,
    val isServiceGeometry: Boolean = false
) {
    val hasExplicitLimit: Boolean
        get() = !forwardLimit.isUnknown || !backwardLimit.isUnknown
}

sealed interface WayTagEvaluation {
    data class Included(val road: ParsedRoadTags) : WayTagEvaluation
    data class Excluded(val reason: WayExclusionReason) : WayTagEvaluation
}

/**
 * Deterministic OSM tag evaluator for drivable roads:
 *
 * - Retains untagged drivable roads and traversable road-like `highway=service` ways (excluding
 *   `service=driveway|parking_aisle|drive-through|emergency_access` and `area=yes` polygons) as
 *   `UNKNOWN` match candidates.
 * - Excludes ways with effective motorcar access `no|private|agricultural|forestry|official|permit|
 *   delivery|military`, unsupported `highway` values (`construction`, `proposed`, `track`,
 *   `footway`, `cycleway`, `path`, `pedestrian`, `steps`), `area=yes` polygons, and `route=ferry`.
 * - Parses explicit `maxspeed`, `maxspeed:forward`, `maxspeed:backward`, and fallback
 *   `zone:maxspeed` (`DE:30`, `FR:30`, `NL:30`, `GB:20 mph`, etc.).
 * - Marks directions affected by unevaluated conditional car speed limits (`maxspeed:*:conditional`
 *   and `zone:maxspeed:*:conditional`) `UNKNOWN`. Ignores advisory limits, unconditional
 *   lane-specific limits, semicolon multi-values, and non-numeric keywords (`signals`, `variable`,
 *   `implicit`, `default`, `walk`, `national`, etc.).
 * - Handles `oneway=yes|true|1`, `oneway=-1|reverse` (swapping legal limit into backward slot),
 *   `oneway=no|false|0|reversible|alternating`, and OSM's implicit `oneway=yes` on `motorway` and
 *   `junction=roundabout|circular`.
 * - Clamps OSM `layer` to `-5..+5` and preserves `bridge` / `tunnel` hints.
 */
object RoadTagParser {

    private val RESTRICTED_ACCESS_VALUES = setOf(
        "no", "private", "agricultural", "forestry", "official", "permit", "delivery", "military"
    )
    private val MOTORCAR_ACCESS_KEYS = listOf("motorcar", "motor_vehicle", "vehicle", "access")
    private val MOTORCAR_ACCESS_VALUES = RESTRICTED_ACCESS_VALUES + setOf(
        "yes", "designated", "permissive", "destination", "customers", "discouraged", "public"
    )
    private val EXCLUDED_SERVICE_SUBTYPES = setOf("driveway", "parking_aisle", "drive-through")
    private val RESTRICTED_SERVICE_SUBTYPES = setOf("emergency_access")
    private val CONDITIONAL_CAR_LIMIT_QUALIFIERS =
        setOf("vehicle", "motor_vehicle", "motorcar", "forward", "backward", "lanes")
    private val FALSY_VALUES = setOf("", "no", "false", "0")

    private val MPH_REGEX = Regex("""^(\d{1,3})\s*mph$""")
    private val KMH_REGEX = Regex("""^(\d{1,3})\s*(?:km/h|kph|kmh)$""")
    private val BARE_NUMBER_REGEX = Regex("""^(\d{1,3})$""")

    // Matches e.g. "de:30", "fr:30", "nl:30", "gb:20 mph", "us-ca:25 mph", "de:zone30", "de:zone:30"
    private val ZONE_MAXSPEED_REGEX = Regex(
        """^([a-z]{2})(?:-[a-z0-9]{1,4})?:(?:zone:?)?(\d{1,3})(?:\s*(mph|km/h|kph|kmh))?$"""
    )

    fun evaluate(
        tags: Map<String, String>,
        countryCode: String,
        bareNumberPolicy: BareNumberPolicy = BareNumberPolicy.QUARANTINE_MPH_REGIONS
    ): WayTagEvaluation {
        val route = normalize(tags["route"])
        if (route == "ferry") {
            return WayTagEvaluation.Excluded(WayExclusionReason.FERRY_ROUTE)
        }

        if (isTruthyTag(tags["area"])) {
            return WayTagEvaluation.Excluded(WayExclusionReason.NOT_DRIVABLE_HIGHWAY)
        }

        val highwayTag = normalize(tags["highway"])
        val isService = highwayTag == "service"
        if (isService) {
            val serviceSubtype = normalize(tags["service"])
            if (serviceSubtype in EXCLUDED_SERVICE_SUBTYPES) {
                return WayTagEvaluation.Excluded(WayExclusionReason.NOT_DRIVABLE_HIGHWAY)
            }
            if (serviceSubtype in RESTRICTED_SERVICE_SUBTYPES) {
                return WayTagEvaluation.Excluded(WayExclusionReason.RESTRICTED_ACCESS)
            }
        }
        // SLIM v1 has no dedicated service class. Map retained traversable service roads to
        // RESIDENTIAL with UNKNOWN limits so they compete at local speeds (<= 17 m/s) without
        // degrading high-speed highway arterials (> 22 m/s) to MEDIUM confidence.
        val highwayClass = if (isService) HighwayClass.RESIDENTIAL else {
            HighwayClass.fromOsmTag(highwayTag)
                ?: return WayTagEvaluation.Excluded(WayExclusionReason.NOT_DRIVABLE_HIGHWAY)
        }

        val motorcarAccess = MOTORCAR_ACCESS_KEYS.firstNotNullOfOrNull { key ->
            normalize(tags[key])?.takeIf { it in MOTORCAR_ACCESS_VALUES }
        }
        if (motorcarAccess in RESTRICTED_ACCESS_VALUES) {
            return WayTagEvaluation.Excluded(WayExclusionReason.RESTRICTED_ACCESS)
        }

        val onewayMode = parseOneway(tags["oneway"], highwayClass, tags["junction"])
        val normalizedCountry = countryCode.trim().uppercase(Locale.ROOT)
        val signStyle = RoadSignRegions.signStyleForCountry(normalizedCountry)
        val countryUsesMph = RoadSignRegions.usesMilesPerHour(normalizedCountry)
        val bareHits = mutableListOf<BareNumberHit>()

        val hasMaxspeed = tags.containsKey("maxspeed")
        val hasZoneMaxspeed = tags.containsKey("zone:maxspeed")
        val hasForward = tags.containsKey("maxspeed:forward")
        val hasBackward = tags.containsKey("maxspeed:backward")

        val baseLimit = when {
            isService -> EncodedSpeedLimit.UNKNOWN
            hasMaxspeed -> parseSpeedValue(
                raw = tags["maxspeed"],
                tagKey = "maxspeed",
                highwayClass = highwayClass,
                normalizedCountry = normalizedCountry,
                countryUsesMph = countryUsesMph,
                bareNumberPolicy = bareNumberPolicy,
                bareHits = bareHits
            )
            hasZoneMaxspeed -> parseZoneMaxspeed(
                raw = tags["zone:maxspeed"],
                highwayClass = highwayClass,
                fallbackCountryUsesMph = countryUsesMph,
                bareNumberPolicy = bareNumberPolicy,
                bareHits = bareHits
            )
            else -> EncodedSpeedLimit.UNKNOWN
        }

        var rawForward = if (!isService && hasForward) {
            parseSpeedValue(
                raw = tags["maxspeed:forward"],
                tagKey = "maxspeed:forward",
                highwayClass = highwayClass,
                normalizedCountry = normalizedCountry,
                countryUsesMph = countryUsesMph,
                bareNumberPolicy = bareNumberPolicy,
                bareHits = bareHits
            )
        } else {
            baseLimit
        }

        var rawBackward = if (!isService && hasBackward) {
            parseSpeedValue(
                raw = tags["maxspeed:backward"],
                tagKey = "maxspeed:backward",
                highwayClass = highwayClass,
                normalizedCountry = normalizedCountry,
                countryUsesMph = countryUsesMph,
                bareNumberPolicy = bareNumberPolicy,
                bareHits = bareHits
            )
        } else {
            baseLimit
        }

        // SLIM v1 carries static limits only. A conditional limit may supersede the static
        // value, so withhold that direction whenever we cannot evaluate the condition.
        if (!rawForward.isUnknown || !rawBackward.isUnknown) {
            for ((key, rawValue) in tags) {
                if (normalize(rawValue).isNullOrEmpty()) continue
                if (!key.endsWith(":conditional")) continue
                val isZoneConditional: Boolean
                val dropLeading = when {
                    key.startsWith("maxspeed:") -> {
                        isZoneConditional = false
                        1
                    }
                    key.startsWith("zone:maxspeed:") -> {
                        isZoneConditional = true
                        2
                    }
                    else -> continue
                }
                val qualifiers = key.split(':').drop(dropLeading).dropLast(1)
                if (qualifiers.any { it !in CONDITIONAL_CAR_LIMIT_QUALIFIERS }) continue
                if ("backward" !in qualifiers && (!isZoneConditional || (!hasMaxspeed && !hasForward))) {
                    rawForward = EncodedSpeedLimit.UNKNOWN
                }
                if ("forward" !in qualifiers && (!isZoneConditional || (!hasMaxspeed && !hasBackward))) {
                    rawBackward = EncodedSpeedLimit.UNKNOWN
                }
                if (rawForward.isUnknown && rawBackward.isUnknown) break
            }
        }

        // Map directional tags onto geometry travel direction (forward = node[0]->node[last],
        // backward = node[last]->node[0]). For oneway=-1 (BACKWARD_ONLY), legal travel runs along
        // backward, so legal limit lives in backwardLimit and illegal forwardLimit is UNKNOWN.
        val (forwardLimit, backwardLimit) = when (onewayMode) {
            OnewayMode.BIDIRECTIONAL -> rawForward to rawBackward
            OnewayMode.FORWARD_ONLY -> rawForward to EncodedSpeedLimit.UNKNOWN
            OnewayMode.BACKWARD_ONLY -> EncodedSpeedLimit.UNKNOWN to rawBackward
        }

        val layer = parseLayer(tags["layer"])
        val isBridge = isTruthyTag(tags["bridge"])
        val isTunnel = isTruthyTag(tags["tunnel"])

        return WayTagEvaluation.Included(
            ParsedRoadTags(
                highwayClass = highwayClass,
                onewayMode = onewayMode,
                signStyle = signStyle,
                forwardLimit = forwardLimit,
                backwardLimit = backwardLimit,
                layer = layer,
                isBridge = isBridge,
                isTunnel = isTunnel,
                bareNumberHits = bareHits,
                isServiceGeometry = isService
            )
        )
    }

    internal fun parseSpeedValue(
        raw: String?,
        tagKey: String,
        highwayClass: HighwayClass,
        normalizedCountry: String,
        countryUsesMph: Boolean,
        bareNumberPolicy: BareNumberPolicy,
        bareHits: MutableList<BareNumberHit>
    ): EncodedSpeedLimit {
        val value = normalize(raw) ?: return EncodedSpeedLimit.UNKNOWN
        if (value.isEmpty() || ';' in value) return EncodedSpeedLimit.UNKNOWN
        if (value == "none") {
            // Restrict UNLIMITED strictly to German Autobahn/Kraftfahrstrasse (DE motorway/trunk).
            // Outside DE (and on residential/local streets globally), mappers frequently tag
            // `maxspeed=none` to mean "no speed sign posted" -> map safely to UNKNOWN.
            val isGermanAutobahn = normalizedCountry == "DE" &&
                (highwayClass == HighwayClass.MOTORWAY || highwayClass == HighwayClass.TRUNK)
            return if (isGermanAutobahn) EncodedSpeedLimit.UNLIMITED else EncodedSpeedLimit.UNKNOWN
        }

        MPH_REGEX.matchEntire(value)?.let { m ->
            val speed = m.groupValues[1].toIntOrNull() ?: return EncodedSpeedLimit.UNKNOWN
            return if (speed in 1..EncodedSpeedLimit.MAX_MPH_VALUE) {
                EncodedSpeedLimit.known(speed, SpeedLimitUnit.MPH)
            } else {
                EncodedSpeedLimit.UNKNOWN
            }
        }

        KMH_REGEX.matchEntire(value)?.let { m ->
            val speed = m.groupValues[1].toIntOrNull() ?: return EncodedSpeedLimit.UNKNOWN
            return if (speed in 1..EncodedSpeedLimit.MAX_KMH_VALUE) {
                EncodedSpeedLimit.known(speed, SpeedLimitUnit.KMH)
            } else {
                EncodedSpeedLimit.UNKNOWN
            }
        }

        BARE_NUMBER_REGEX.matchEntire(value)?.let { m ->
            val speed = m.groupValues[1].toIntOrNull() ?: return EncodedSpeedLimit.UNKNOWN
            if (countryUsesMph) {
                val quarantine = bareNumberPolicy == BareNumberPolicy.QUARANTINE_MPH_REGIONS
                bareHits += BareNumberHit(
                    tagKey = tagKey,
                    rawValue = value,
                    highwayClass = highwayClass,
                    quarantined = quarantine
                )
                if (quarantine) {
                    return EncodedSpeedLimit.UNKNOWN
                }
            }
            return if (speed in 1..EncodedSpeedLimit.MAX_KMH_VALUE) {
                EncodedSpeedLimit.known(speed, SpeedLimitUnit.KMH)
            } else {
                EncodedSpeedLimit.UNKNOWN
            }
        }

        // Everything else (signals, variable, implicit, default, walk, national, urban, rural, etc.)
        return EncodedSpeedLimit.UNKNOWN
    }

    internal fun parseZoneMaxspeed(
        raw: String?,
        highwayClass: HighwayClass,
        fallbackCountryUsesMph: Boolean,
        bareNumberPolicy: BareNumberPolicy,
        bareHits: MutableList<BareNumberHit>
    ): EncodedSpeedLimit {
        val value = normalize(raw) ?: return EncodedSpeedLimit.UNKNOWN
        if (value.isEmpty() || ';' in value) return EncodedSpeedLimit.UNKNOWN

        val match = ZONE_MAXSPEED_REGEX.matchEntire(value) ?: return EncodedSpeedLimit.UNKNOWN
        val prefixCountry = match.groupValues[1].uppercase(Locale.ROOT)
        val speed = match.groupValues[2].toIntOrNull() ?: return EncodedSpeedLimit.UNKNOWN
        val explicitUnit = match.groupValues[3]

        return when {
            explicitUnit == "mph" -> if (speed in 1..EncodedSpeedLimit.MAX_MPH_VALUE) {
                EncodedSpeedLimit.known(speed, SpeedLimitUnit.MPH)
            } else {
                EncodedSpeedLimit.UNKNOWN
            }
            explicitUnit.isNotEmpty() -> if (speed in 1..EncodedSpeedLimit.MAX_KMH_VALUE) {
                EncodedSpeedLimit.known(speed, SpeedLimitUnit.KMH)
            } else {
                EncodedSpeedLimit.UNKNOWN
            }
            else -> {
                val zoneUsesMph = RoadSignRegions.usesMilesPerHour(prefixCountry) ||
                    (prefixCountry.isEmpty() && fallbackCountryUsesMph)
                if (zoneUsesMph) {
                    val quarantine = bareNumberPolicy == BareNumberPolicy.QUARANTINE_MPH_REGIONS
                    bareHits += BareNumberHit(
                        tagKey = "zone:maxspeed",
                        rawValue = value,
                        highwayClass = highwayClass,
                        quarantined = quarantine
                    )
                    if (quarantine) return EncodedSpeedLimit.UNKNOWN
                }
                if (speed in 1..EncodedSpeedLimit.MAX_KMH_VALUE) {
                    EncodedSpeedLimit.known(speed, SpeedLimitUnit.KMH)
                } else {
                    EncodedSpeedLimit.UNKNOWN
                }
            }
        }
    }

    private fun parseOneway(
        rawOneway: String?,
        highwayClass: HighwayClass,
        rawJunction: String?
    ): OnewayMode {
        return when (normalize(rawOneway)) {
            "yes", "true", "1" -> OnewayMode.FORWARD_ONLY
            "-1", "reverse" -> OnewayMode.BACKWARD_ONLY
            "no", "false", "0", "reversible", "alternating" -> OnewayMode.BIDIRECTIONAL
            else -> {
                val junction = normalize(rawJunction)
                if (highwayClass == HighwayClass.MOTORWAY ||
                    junction == "roundabout" ||
                    junction == "circular"
                ) {
                    OnewayMode.FORWARD_ONLY
                } else {
                    OnewayMode.BIDIRECTIONAL
                }
            }
        }
    }

    private fun parseLayer(rawLayer: String?): Int {
        val s = normalize(rawLayer) ?: return 0
        if (s.isEmpty() || ';' in s) return 0
        val parsed = s.toIntOrNull() ?: return 0
        return parsed.coerceIn(SlimRoadRecord.MIN_LAYER, SlimRoadRecord.MAX_LAYER)
    }

    private fun isTruthyTag(raw: String?): Boolean {
        val v = normalize(raw) ?: return false
        return v !in FALSY_VALUES
    }

    private fun normalize(raw: String?): String? = raw?.trim()?.lowercase(Locale.ROOT)
}
