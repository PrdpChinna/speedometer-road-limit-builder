package com.prdpchinna.speedometer.roadlimit.builder.osm

import com.prdpchinna.speedometer.roadlimit.builder.model.BareNumberPolicy
import com.prdpchinna.speedometer.roadlimit.builder.model.EncodedSpeedLimit
import com.prdpchinna.speedometer.roadlimit.builder.model.HighwayClass
import com.prdpchinna.speedometer.roadlimit.builder.model.OnewayMode
import com.prdpchinna.speedometer.roadlimit.builder.model.RoadSignStyle
import com.prdpchinna.speedometer.roadlimit.builder.model.SpeedLimitUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoadTagParserTest {

    private fun include(
        tags: Map<String, String>,
        country: String = "US",
        policy: BareNumberPolicy = BareNumberPolicy.QUARANTINE_MPH_REGIONS
    ): ParsedRoadTags {
        val eval = RoadTagParser.evaluate(tags, country, policy)
        assertTrue("Expected Included for $tags, got $eval", eval is WayTagEvaluation.Included)
        return (eval as WayTagEvaluation.Included).road
    }

    private fun exclude(tags: Map<String, String>, expected: WayExclusionReason) {
        val eval = RoadTagParser.evaluate(tags, "US")
        assertEquals(WayTagEvaluation.Excluded(expected), eval)
    }

    @Test
    fun parsesStandardAndSpacelessUnits() {
        val mphSpaced = include(mapOf("highway" to "primary", "maxspeed" to "65 mph"), "US")
        assertEquals(EncodedSpeedLimit.known(65, SpeedLimitUnit.MPH), mphSpaced.forwardLimit)
        assertEquals(EncodedSpeedLimit.known(65, SpeedLimitUnit.MPH), mphSpaced.backwardLimit)

        val mphSpaceless = include(mapOf("highway" to "secondary", "maxspeed" to "50mph"), "GB")
        assertEquals(EncodedSpeedLimit.known(50, SpeedLimitUnit.MPH), mphSpaceless.forwardLimit)

        val kmhSpaced = include(mapOf("highway" to "primary", "maxspeed" to "100 km/h"), "AU")
        assertEquals(EncodedSpeedLimit.known(100, SpeedLimitUnit.KMH), kmhSpaced.forwardLimit)

        val kphSpaceless = include(mapOf("highway" to "primary", "maxspeed" to "80kph"), "IN")
        assertEquals(EncodedSpeedLimit.known(80, SpeedLimitUnit.KMH), kphSpaceless.forwardLimit)

        val kmhSpaceless = include(mapOf("highway" to "residential", "maxspeed" to "30kmh"), "DE")
        assertEquals(EncodedSpeedLimit.known(30, SpeedLimitUnit.KMH), kmhSpaceless.forwardLimit)
    }

    @Test
    fun bareNumbersRespectPolicyAndAuditMphRegions() {
        // Non-mph countries (DE, IN, AU) always parse bare numbers as km/h per OSM spec
        for (cc in listOf("DE", "IN", "AU", "CA")) {
            val res = include(
                mapOf("highway" to "primary", "maxspeed" to "60"),
                country = cc,
                policy = BareNumberPolicy.QUARANTINE_MPH_REGIONS
            )
            assertEquals(EncodedSpeedLimit.known(60, SpeedLimitUnit.KMH), res.forwardLimit)
            assertTrue("Expected no mph bare-number hit for $cc", res.bareNumberHits.isEmpty())
        }

        // In US/GB under QUARANTINE_MPH_REGIONS, bare numbers are quarantined as UNKNOWN + audited
        for (cc in listOf("US", "GB")) {
            val res = include(
                mapOf("highway" to "trunk", "maxspeed" to "55"),
                country = cc,
                policy = BareNumberPolicy.QUARANTINE_MPH_REGIONS
            )
            assertEquals(EncodedSpeedLimit.UNKNOWN, res.forwardLimit)
            assertEquals(1, res.bareNumberHits.size)
            assertTrue(res.bareNumberHits[0].quarantined)
            assertEquals("55", res.bareNumberHits[0].rawValue)
        }

        // In US under OSM_SPEC_KMH, bare number parses as km/h AND still records audit hit
        val specRes = include(
            mapOf("highway" to "trunk", "maxspeed" to "55"),
            country = "US",
            policy = BareNumberPolicy.OSM_SPEC_KMH
        )
        assertEquals(EncodedSpeedLimit.known(55, SpeedLimitUnit.KMH), specRes.forwardLimit)
        assertEquals(1, specRes.bareNumberHits.size)
        assertFalse(specRes.bareNumberHits[0].quarantined)
    }

    @Test
    fun parsesZoneMaxspeedOnlyWhenMaxspeedIsAbsent() {
        val deZone = include(mapOf("highway" to "residential", "zone:maxspeed" to "DE:30"), "DE")
        assertEquals(EncodedSpeedLimit.known(30, SpeedLimitUnit.KMH), deZone.forwardLimit)

        val frZone = include(mapOf("highway" to "residential", "zone:maxspeed" to "FR:30"), "FR")
        assertEquals(EncodedSpeedLimit.known(30, SpeedLimitUnit.KMH), frZone.forwardLimit)

        val nlZone = include(mapOf("highway" to "residential", "zone:maxspeed" to "NL:30"), "NL")
        assertEquals(EncodedSpeedLimit.known(30, SpeedLimitUnit.KMH), nlZone.forwardLimit)

        val gbZone = include(mapOf("highway" to "residential", "zone:maxspeed" to "GB:20 mph"), "GB")
        assertEquals(EncodedSpeedLimit.known(20, SpeedLimitUnit.MPH), gbZone.forwardLimit)

        // Non-numeric implicit zone maps to UNKNOWN
        val urbanZone = include(mapOf("highway" to "residential", "zone:maxspeed" to "DE:urban"), "DE")
        assertEquals(EncodedSpeedLimit.UNKNOWN, urbanZone.forwardLimit)

        // Explicit maxspeed wins over zone:maxspeed
        val overridden = include(
            mapOf("highway" to "residential", "maxspeed" to "50", "zone:maxspeed" to "DE:30"),
            "DE"
        )
        assertEquals(EncodedSpeedLimit.known(50, SpeedLimitUnit.KMH), overridden.forwardLimit)
    }

    @Test
    fun parsesForwardAndBackwardDirectionalLimits() {
        val split = include(
            mapOf(
                "highway" to "primary",
                "maxspeed:forward" to "55 mph",
                "maxspeed:backward" to "45 mph"
            ),
            "US"
        )
        assertEquals(OnewayMode.BIDIRECTIONAL, split.onewayMode)
        assertEquals(EncodedSpeedLimit.known(55, SpeedLimitUnit.MPH), split.forwardLimit)
        assertEquals(EncodedSpeedLimit.known(45, SpeedLimitUnit.MPH), split.backwardLimit)

        // Only forward tagged: backward remains UNKNOWN (never silently fabricated)
        val fwdOnly = include(
            mapOf("highway" to "secondary", "maxspeed:forward" to "60"),
            "DE"
        )
        assertEquals(EncodedSpeedLimit.known(60, SpeedLimitUnit.KMH), fwdOnly.forwardLimit)
        assertEquals(EncodedSpeedLimit.UNKNOWN, fwdOnly.backwardLimit)

        // Directional `none` respects the same DE motorway/trunk scoping
        val deDirNone = include(
            mapOf("highway" to "motorway", "oneway" to "no", "maxspeed:forward" to "none", "maxspeed:backward" to "120"),
            "DE"
        )
        assertEquals(EncodedSpeedLimit.UNLIMITED, deDirNone.forwardLimit)
        assertEquals(EncodedSpeedLimit.known(120, SpeedLimitUnit.KMH), deDirNone.backwardLimit)

        val usDirNone = include(
            mapOf("highway" to "motorway", "oneway" to "no", "maxspeed:forward" to "none", "maxspeed:backward" to "65 mph"),
            "US"
        )
        assertEquals(EncodedSpeedLimit.UNKNOWN, usDirNone.forwardLimit)
        assertEquals(EncodedSpeedLimit.known(65, SpeedLimitUnit.MPH), usDirNone.backwardLimit)

        val deResDirNone = include(
            mapOf("highway" to "residential", "maxspeed:forward" to "30", "maxspeed:backward" to "none"),
            "DE"
        )
        assertEquals(EncodedSpeedLimit.known(30, SpeedLimitUnit.KMH), deResDirNone.forwardLimit)
        assertEquals(EncodedSpeedLimit.UNKNOWN, deResDirNone.backwardLimit)
    }

    @Test
    fun ignoresAdvisoryLanesSemicolonsAndNonExplicitKeywords() {
        // maxspeed:advisory must NEVER create or override a regulatory speed limit
        val advisoryOnly = include(
            mapOf("highway" to "motorway_link", "maxspeed:advisory" to "35 mph"),
            "US"
        )
        assertEquals(EncodedSpeedLimit.UNKNOWN, advisoryOnly.forwardLimit)
        assertFalse(advisoryOnly.hasExplicitLimit)

        val advisoryWithLegal = include(
            mapOf("highway" to "primary", "maxspeed" to "55 mph", "maxspeed:advisory" to "35 mph"),
            "US"
        )
        assertEquals(EncodedSpeedLimit.known(55, SpeedLimitUnit.MPH), advisoryWithLegal.forwardLimit)

        // maxspeed:lanes ignored
        val lanesOnly = include(
            mapOf("highway" to "motorway", "maxspeed:lanes" to "100|100|80"),
            "DE"
        )
        assertEquals(EncodedSpeedLimit.UNKNOWN, lanesOnly.forwardLimit)

        // Semicolon multi-values & non-explicit keywords -> UNKNOWN
        val unknownValues = listOf(
            "50;30", "65 mph;55 mph", "signals", "variable", "implicit", "default",
            "walk", "national", "DE:urban", "FR:rural", "0", "999", "999 mph"
        )
        for (raw in unknownValues) {
            val res = include(mapOf("highway" to "primary", "maxspeed" to raw), "DE")
            assertEquals("Expected UNKNOWN for '$raw'", EncodedSpeedLimit.UNKNOWN, res.forwardLimit)
        }

        // Autobahn unlimited -> UNLIMITED strictly on DE motorway & trunk (including lowercase/whitespace input)
        for (deCode in listOf("DE", "de", " DE ")) {
            val autobahnMotorway = include(mapOf("highway" to "motorway", "maxspeed" to "none"), deCode)
            assertEquals("Expected UNLIMITED for country='$deCode'", EncodedSpeedLimit.UNLIMITED, autobahnMotorway.forwardLimit)
            assertTrue(autobahnMotorway.hasExplicitLimit)
        }

        val autobahnTrunk = include(mapOf("highway" to "trunk", "maxspeed" to "none"), "DE")
        assertEquals(EncodedSpeedLimit.UNLIMITED, autobahnTrunk.forwardLimit)

        // DE residential / local roads with maxspeed=none -> UNKNOWN (never Autobahn unlimited)
        for (hw in listOf("primary", "secondary", "unclassified", "residential", "living_street")) {
            val deLocal = include(mapOf("highway" to hw, "maxspeed" to "none"), "DE")
            assertEquals("DE $hw with maxspeed=none must map to UNKNOWN", EncodedSpeedLimit.UNKNOWN, deLocal.forwardLimit)
        }

        // Outside DE, maxspeed=none (mistagged "no sign posted") -> UNKNOWN across all road classes
        for (cc in listOf("US", "GB", "AU", "IN", "FR")) {
            for (hw in listOf("motorway", "trunk", "residential")) {
                val foreignNone = include(mapOf("highway" to hw, "maxspeed" to "none"), cc)
                assertEquals("$cc $hw with maxspeed=none must map to UNKNOWN", EncodedSpeedLimit.UNKNOWN, foreignNone.forwardLimit)
            }
        }
    }

    @Test
    fun conditionalCarLimitsSuppressStaticLimitsAcrossApplicableDirections() {
        val staticTags = mapOf("highway" to "primary", "maxspeed" to "50", "maxspeed:forward" to "40")
        val forward = EncodedSpeedLimit.known(40, SpeedLimitUnit.KMH)
        val backward = EncodedSpeedLimit.known(50, SpeedLimitUnit.KMH)
        val unknown = EncodedSpeedLimit.UNKNOWN
        val cases = listOf(
            "maxspeed:conditional" to (unknown to unknown),
            "maxspeed:vehicle:conditional" to (unknown to unknown),
            "maxspeed:motor_vehicle:conditional" to (unknown to unknown),
            "maxspeed:forward:conditional" to (unknown to backward),
            "maxspeed:backward:conditional" to (forward to unknown),
            "maxspeed:motorcar:backward:conditional" to (forward to unknown),
            "maxspeed:forward:lanes:conditional" to (unknown to backward),
            "maxspeed:lanes:forward:conditional" to (unknown to backward),
            "maxspeed:hgv:conditional" to (forward to backward),
            "maxspeed:advisory:conditional" to (forward to backward)
        )
        for ((key, limits) in cases) {
            val road = include(staticTags + (key to "30 @ (Mo-Fr 07:00-09:00)"), "DE")
            assertEquals(key, limits, road.forwardLimit to road.backwardLimit)
        }

        // Blank conditional values must not wipe valid static limits
        val blankConditional = include(staticTags + ("maxspeed:conditional" to "   "), "DE")
        assertEquals(forward to backward, blankConditional.forwardLimit to blankConditional.backwardLimit)

        // zone:maxspeed fallback respects both maxspeed:conditional and zone:maxspeed:*:conditional
        val zoneLimit = EncodedSpeedLimit.known(30, SpeedLimitUnit.KMH)
        val zoneWithMaxspeedCond = include(
            mapOf(
                "highway" to "residential",
                "zone:maxspeed" to "DE:30",
                "maxspeed:conditional" to "20 @ (Mo-Fr 07:00-09:00)"
            ),
            "DE"
        )
        assertEquals(unknown to unknown, zoneWithMaxspeedCond.forwardLimit to zoneWithMaxspeedCond.backwardLimit)

        val zoneWithZoneCond = include(
            mapOf(
                "highway" to "residential",
                "zone:maxspeed" to "DE:30",
                "zone:maxspeed:conditional" to "DE:20 @ (Mo-Fr 07:00-09:00)"
            ),
            "DE"
        )
        assertEquals(unknown to unknown, zoneWithZoneCond.forwardLimit to zoneWithZoneCond.backwardLimit)

        val zoneWithForwardOverride = include(
            mapOf(
                "highway" to "residential",
                "zone:maxspeed" to "DE:30",
                "maxspeed:forward" to "40",
                "zone:maxspeed:conditional" to "DE:20 @ (Mo-Fr 07:00-09:00)"
            ),
            "DE"
        )
        assertEquals(forward to unknown, zoneWithForwardOverride.forwardLimit to zoneWithForwardOverride.backwardLimit)

        val explicitOverridesZoneCond = include(
            mapOf(
                "highway" to "residential",
                "maxspeed" to "50",
                "zone:maxspeed" to "DE:30",
                "zone:maxspeed:conditional" to "DE:20 @ (Mo-Fr 07:00-09:00)"
            ),
            "DE"
        )
        assertEquals(backward to backward, explicitOverridesZoneCond.forwardLimit to explicitOverridesZoneCond.backwardLimit)

        val zoneDirectionalCond = include(
            mapOf(
                "highway" to "residential",
                "zone:maxspeed" to "DE:30",
                "zone:maxspeed:forward:conditional" to "DE:20 @ (Mo-Fr 07:00-09:00)"
            ),
            "DE"
        )
        assertEquals(unknown to zoneLimit, zoneDirectionalCond.forwardLimit to zoneDirectionalCond.backwardLimit)
    }

    @Test
    fun conditionalLimitOverridesUnlimitedAndRespectsReverseOneway() {
        val road = include(
            mapOf(
                "highway" to "motorway",
                "oneway" to "-1",
                "maxspeed" to "none",
                "maxspeed:backward:conditional" to "100 @ wet"
            ),
            "DE"
        )

        assertEquals(OnewayMode.BACKWARD_ONLY, road.onewayMode)
        assertEquals(EncodedSpeedLimit.UNKNOWN, road.forwardLimit)
        assertEquals(EncodedSpeedLimit.UNKNOWN, road.backwardLimit)
        assertFalse(road.hasExplicitLimit)
    }

    @Test
    fun handlesOnewayModesAndBackwardSwap() {
        val fwd = include(mapOf("highway" to "primary", "oneway" to "yes", "maxspeed" to "50 mph"), "US")
        assertEquals(OnewayMode.FORWARD_ONLY, fwd.onewayMode)
        assertEquals(EncodedSpeedLimit.known(50, SpeedLimitUnit.MPH), fwd.forwardLimit)
        assertEquals(EncodedSpeedLimit.UNKNOWN, fwd.backwardLimit)

        // oneway=-1: legal travel is backward, so base maxspeed moves to backwardLimit and forward is UNKNOWN
        val bwd = include(mapOf("highway" to "primary", "oneway" to "-1", "maxspeed" to "50 mph"), "US")
        assertEquals(OnewayMode.BACKWARD_ONLY, bwd.onewayMode)
        assertEquals(EncodedSpeedLimit.UNKNOWN, bwd.forwardLimit)
        assertEquals(EncodedSpeedLimit.known(50, SpeedLimitUnit.MPH), bwd.backwardLimit)

        // oneway=reverse with explicit forward/backward tags uses backward for legal travel
        val revExplicit = include(
            mapOf(
                "highway" to "primary",
                "oneway" to "reverse",
                "maxspeed:forward" to "30 mph",
                "maxspeed:backward" to "45 mph"
            ),
            "US"
        )
        assertEquals(OnewayMode.BACKWARD_ONLY, revExplicit.onewayMode)
        assertEquals(EncodedSpeedLimit.UNKNOWN, revExplicit.forwardLimit)
        assertEquals(EncodedSpeedLimit.known(45, SpeedLimitUnit.MPH), revExplicit.backwardLimit)

        // Reversible and alternating treated as bidirectional without one-way rejection
        for (mode in listOf("reversible", "alternating", "no")) {
            val bi = include(mapOf("highway" to "trunk", "oneway" to mode, "maxspeed" to "60 mph"), "US")
            assertEquals(OnewayMode.BIDIRECTIONAL, bi.onewayMode)
            assertEquals(EncodedSpeedLimit.known(60, SpeedLimitUnit.MPH), bi.forwardLimit)
            assertEquals(EncodedSpeedLimit.known(60, SpeedLimitUnit.MPH), bi.backwardLimit)
        }

        // Motorway and roundabout imply oneway=yes unless oneway=no is explicit
        val motorwayImplicit = include(mapOf("highway" to "motorway", "maxspeed" to "70 mph"), "US")
        assertEquals(OnewayMode.FORWARD_ONLY, motorwayImplicit.onewayMode)

        val roundaboutImplicit = include(
            mapOf("highway" to "tertiary", "junction" to "roundabout", "maxspeed" to "30"),
            "DE"
        )
        assertEquals(OnewayMode.FORWARD_ONLY, roundaboutImplicit.onewayMode)

        val motorwayExplicitNo = include(
            mapOf("highway" to "motorway", "oneway" to "no", "maxspeed" to "100"),
            "DE"
        )
        assertEquals(OnewayMode.BIDIRECTIONAL, motorwayExplicitNo.onewayMode)
    }

    @Test
    fun excludesNonDrivableAndRestrictedAccessWaysAndRetainsUntaggedDrivableRoads() {
        // Excluded highways
        for (hw in listOf("construction", "proposed", "footway", "cycleway", "path", "pedestrian", "steps", "track")) {
            exclude(mapOf("highway" to hw, "maxspeed" to "30"), WayExclusionReason.NOT_DRIVABLE_HIGHWAY)
        }
        // Ferry route
        exclude(mapOf("route" to "ferry", "highway" to "trunk"), WayExclusionReason.FERRY_ROUTE)
        // Restricted access
        for (key in listOf("access", "vehicle", "motor_vehicle", "motorcar")) {
            for (v in listOf("no", "private")) {
                exclude(mapOf("highway" to "residential", key to v), WayExclusionReason.RESTRICTED_ACCESS)
            }
        }
        // All 13 included highway classes retained even when untagged
        for (hw in HighwayClass.entries) {
            val res = include(mapOf("highway" to hw.osmTag), "US")
            assertEquals(hw, res.highwayClass)
            assertEquals(EncodedSpeedLimit.UNKNOWN, res.forwardLimit)
            assertFalse(res.hasExplicitLimit)
        }
    }

    @Test
    fun usesMostSpecificRecognizedMotorcarAccessTag() {
        val road = mapOf("highway" to "residential", "maxspeed" to "25 mph")
        val limit = EncodedSpeedLimit.known(25, SpeedLimitUnit.MPH)

        assertEquals(limit, include(road + mapOf("access" to "private", "vehicle" to "permissive")).forwardLimit)
        assertEquals(limit, include(road + mapOf("vehicle" to "private", "motor_vehicle" to "yes")).forwardLimit)
        assertEquals(limit, include(road + mapOf("motor_vehicle" to "no", "motorcar" to "yes")).forwardLimit)
        assertEquals(limit, include(road + mapOf("access" to "no", "motor_vehicle" to "destination")).forwardLimit)
        assertEquals(limit, include(road + mapOf("access" to "private", "motor_vehicle" to "customers")).forwardLimit)
        exclude(road + mapOf("access" to "yes", "motorcar" to "private"), WayExclusionReason.RESTRICTED_ACCESS)
        exclude(road + mapOf("access" to "no", "motor_vehicle" to "unknown"), WayExclusionReason.RESTRICTED_ACCESS)
        for (specialRestricted in listOf("agricultural", "forestry", "official", "permit", "delivery", "military")) {
            exclude(
                road + mapOf("access" to "no", "motor_vehicle" to specialRestricted),
                WayExclusionReason.RESTRICTED_ACCESS
            )
            exclude(
                road + mapOf("motor_vehicle" to specialRestricted),
                WayExclusionReason.RESTRICTED_ACCESS
            )
        }
    }

    @Test
    fun retainsTraversableServiceRoadsAsUnknownResidentialGeometryAndExcludesMicroSubtypes() {
        val tags = mapOf("highway" to "service", "maxspeed" to "20 mph", "maxspeed:forward" to "15 mph")
        val road = include(tags + mapOf("access" to "no", "motor_vehicle" to "yes", "oneway" to "yes"))

        assertEquals(HighwayClass.RESIDENTIAL, road.highwayClass)
        assertTrue(road.isServiceGeometry)
        assertEquals(OnewayMode.FORWARD_ONLY, road.onewayMode)
        assertEquals(EncodedSpeedLimit.UNKNOWN, road.forwardLimit)
        assertEquals(EncodedSpeedLimit.UNKNOWN, road.backwardLimit)
        assertFalse(road.hasExplicitLimit)

        val alley = include(tags + ("service" to "alley"))
        assertEquals(HighwayClass.RESIDENTIAL, alley.highwayClass)
        assertTrue(alley.isServiceGeometry)
        assertEquals(EncodedSpeedLimit.UNKNOWN, alley.forwardLimit)

        exclude(tags + ("access" to "private"), WayExclusionReason.RESTRICTED_ACCESS)
        exclude(tags + ("service" to "emergency_access"), WayExclusionReason.RESTRICTED_ACCESS)
        exclude(tags + ("service" to "driveway"), WayExclusionReason.NOT_DRIVABLE_HIGHWAY)
        exclude(tags + ("service" to "parking_aisle"), WayExclusionReason.NOT_DRIVABLE_HIGHWAY)
        exclude(tags + ("service" to "drive-through"), WayExclusionReason.NOT_DRIVABLE_HIGHWAY)
        exclude(tags + ("area" to "yes"), WayExclusionReason.NOT_DRIVABLE_HIGHWAY)
        exclude(
            mapOf("highway" to "residential", "area" to "yes"),
            WayExclusionReason.NOT_DRIVABLE_HIGHWAY
        )
        assertFalse(include(mapOf("highway" to "residential", "area" to "no")).isServiceGeometry)
    }

    @Test
    fun clampsLayerRangeAndClassifiesRegionalSignStyles() {
        assertEquals(-5, include(mapOf("highway" to "motorway", "layer" to "-8")).layer)
        assertEquals(-5, include(mapOf("highway" to "motorway", "layer" to "-5")).layer)
        assertEquals(0, include(mapOf("highway" to "motorway")).layer)
        assertEquals(3, include(mapOf("highway" to "motorway", "layer" to "+3", "bridge" to "yes")).layer)
        assertEquals(5, include(mapOf("highway" to "motorway", "layer" to "9")).layer)

        val bridgeTunnel = include(
            mapOf("highway" to "primary", "bridge" to "viaduct", "tunnel" to "no", "layer" to "2")
        )
        assertTrue(bridgeTunnel.isBridge)
        assertFalse(bridgeTunnel.isTunnel)

        val tunnel = include(mapOf("highway" to "primary", "tunnel" to "yes", "layer" to "-2"))
        assertFalse(tunnel.isBridge)
        assertTrue(tunnel.isTunnel)

        // Regional sign style classification
        for (cc in listOf("US", "CA", "PR", "GU")) {
            assertEquals(RoadSignStyle.MUTCD_RECTANGLE, include(mapOf("highway" to "primary"), cc).signStyle)
        }
        for (cc in listOf("GB", "AU", "NZ", "DE", "FR", "IN", "JP")) {
            assertEquals(RoadSignStyle.VIENNA_CIRCLE, include(mapOf("highway" to "primary"), cc).signStyle)
        }
    }
}
