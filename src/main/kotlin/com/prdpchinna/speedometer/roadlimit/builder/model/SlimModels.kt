package com.prdpchinna.speedometer.roadlimit.builder.model

/**
 * Drivable OSM highway classes retained in SLIM v1 tiles.
 * Exact 4-bit codes (0..12) are frozen for formatVersion 1.
 */
enum class HighwayClass(val code: Int, val osmTag: String, val isTier1Corridor: Boolean) {
    MOTORWAY(0, "motorway", true),
    MOTORWAY_LINK(1, "motorway_link", false),
    TRUNK(2, "trunk", true),
    TRUNK_LINK(3, "trunk_link", false),
    PRIMARY(4, "primary", true),
    PRIMARY_LINK(5, "primary_link", false),
    SECONDARY(6, "secondary", false),
    SECONDARY_LINK(7, "secondary_link", false),
    TERTIARY(8, "tertiary", false),
    TERTIARY_LINK(9, "tertiary_link", false),
    UNCLASSIFIED(10, "unclassified", false),
    RESIDENTIAL(11, "residential", false),
    LIVING_STREET(12, "living_street", false);

    companion object {
        private val BY_OSM_TAG = entries.associateBy { it.osmTag }
        private val BY_CODE = entries.associateBy { it.code }

        fun fromOsmTag(tag: String?): HighwayClass? = tag?.let { BY_OSM_TAG[it] }

        fun fromCode(code: Int): HighwayClass =
            BY_CODE[code] ?: throw IllegalArgumentException("Unknown HighwayClass code: $code")
    }
}

/**
 * Legal travel direction relative to polyline node order (node[0] -> node[last]).
 * 2-bit codes (0..2) are frozen for formatVersion 1.
 */
enum class OnewayMode(val code: Int) {
    BIDIRECTIONAL(0),
    FORWARD_ONLY(1),
    BACKWARD_ONLY(2);

    companion object {
        private val BY_CODE = entries.associateBy { it.code }

        fun fromCode(code: Int): OnewayMode =
            BY_CODE[code] ?: throw IllegalArgumentException("Unknown OnewayMode code: $code")
    }
}

/**
 * Regional posted speed-limit sign visual style embedded per road record.
 * 1-bit codes (0..1) are frozen for formatVersion 1.
 */
enum class RoadSignStyle(val code: Int) {
    VIENNA_CIRCLE(0),
    MUTCD_RECTANGLE(1);

    companion object {
        fun fromCode(code: Int): RoadSignStyle = when (code) {
            0 -> VIENNA_CIRCLE
            1 -> MUTCD_RECTANGLE
            else -> throw IllegalArgumentException("Unknown RoadSignStyle code: $code")
        }
    }
}

enum class SpeedLimitUnit(val bitMask: Int) {
    KMH(0x0000),
    MPH(0x8000);
}

/**
 * Policy for handling bare numeric OSM `maxspeed` values (e.g. `maxspeed=55` without unit suffix)
 * in countries where signs are posted in mph (US, GB, etc.).
 */
enum class BareNumberPolicy {
    /** Strictly follow the OSM specification: bare numeric values mean km/h everywhere. */
    OSM_SPEC_KMH,

    /**
     * Safety quarantine: in mph regions (US, GB, etc.), treat bare numeric `maxspeed` tags as
     * UNKNOWN instead of silently interpreting e.g. `55` as `55 km/h` (~34 mph).
     */
    QUARANTINE_MPH_REGIONS;

    companion object {
        fun parse(value: String): BareNumberPolicy = when (value.trim().lowercase()) {
            "osm-kmh", "osm_spec_kmh", "kmh" -> OSM_SPEC_KMH
            "quarantine-mph", "quarantine-mph-regions", "quarantine_mph_regions" -> QUARANTINE_MPH_REGIONS
            else -> throw IllegalArgumentException(
                "Unknown bare-number policy '$value'. Expected 'osm-kmh' or 'quarantine-mph-regions'."
            )
        }
    }
}

/**
 * Compact 16-bit unsigned encoding for a directional road speed limit in SLIM v1.
 *
 * - `0x0000` -> UNKNOWN (untagged or excluded/non-explicit tag)
 * - `0xFFFF` -> UNLIMITED (`maxspeed=none`, e.g. German Autobahn)
 * - Otherwise: bit 15 = unit (`0 = km/h`, `1 = mph`), bits 0..14 = integer speed value (`1..500`).
 */
@JvmInline
value class EncodedSpeedLimit(val raw: Int) {
    val isUnknown: Boolean get() = raw == RAW_UNKNOWN
    val isUnlimited: Boolean get() = raw == RAW_UNLIMITED
    val isKnown: Boolean get() = raw != RAW_UNKNOWN && raw != RAW_UNLIMITED

    val unit: SpeedLimitUnit
        get() {
            require(isKnown) { "Unit only defined for known speed limits (raw=0x${raw.toString(16)})" }
            return if ((raw and UNIT_MPH_MASK) != 0) SpeedLimitUnit.MPH else SpeedLimitUnit.KMH
        }

    val value: Int
        get() {
            require(isKnown) { "Value only defined for known speed limits (raw=0x${raw.toString(16)})" }
            return raw and VALUE_MASK
        }

    fun toMps(): Float = when {
        !isKnown -> 0f
        unit == SpeedLimitUnit.MPH -> value * MPH_TO_MPS
        else -> value / KMH_PER_MPS
    }

    override fun toString(): String = when {
        isUnknown -> "UNKNOWN"
        isUnlimited -> "UNLIMITED"
        unit == SpeedLimitUnit.MPH -> "$value mph"
        else -> "$value km/h"
    }

    companion object {
        const val RAW_UNKNOWN: Int = 0x0000
        const val RAW_UNLIMITED: Int = 0xFFFF
        private const val UNIT_MPH_MASK: Int = 0x8000
        private const val VALUE_MASK: Int = 0x7FFF

        const val MAX_KMH_VALUE: Int = 250
        const val MAX_MPH_VALUE: Int = 150

        private const val MPH_TO_MPS: Float = 0.44704f
        private const val KMH_PER_MPS: Float = 3.6f

        val UNKNOWN = EncodedSpeedLimit(RAW_UNKNOWN)
        val UNLIMITED = EncodedSpeedLimit(RAW_UNLIMITED)

        fun known(value: Int, unit: SpeedLimitUnit): EncodedSpeedLimit {
            val max = if (unit == SpeedLimitUnit.MPH) MAX_MPH_VALUE else MAX_KMH_VALUE
            require(value in 1..max) { "Speed limit value out of range for $unit: $value" }
            return EncodedSpeedLimit(unit.bitMask or value)
        }

        fun fromRaw(raw: Int): EncodedSpeedLimit {
            require(raw in 0..0xFFFF) { "Raw speed limit out of uint16 range: $raw" }
            if (raw == RAW_UNKNOWN || raw == RAW_UNLIMITED) return EncodedSpeedLimit(raw)
            val unit = if ((raw and UNIT_MPH_MASK) != 0) SpeedLimitUnit.MPH else SpeedLimitUnit.KMH
            val value = raw and VALUE_MASK
            val max = if (unit == SpeedLimitUnit.MPH) MAX_MPH_VALUE else MAX_KMH_VALUE
            require(value in 1..max) { "Decoded speed limit out of range: $value $unit (raw=$raw)" }
            return EncodedSpeedLimit(raw)
        }
    }
}

data class TileKey(val zoom: Int, val x: Int, val y: Int) : Comparable<TileKey> {
    init {
        require(zoom in 0..20) { "Zoom out of range: $zoom" }
        val maxIndex = (1 shl zoom) - 1
        require(x in 0..maxIndex) { "Tile x=$x out of range for zoom $zoom" }
        require(y in 0..maxIndex) { "Tile y=$y out of range for zoom $zoom" }
    }

    val relativeTilePath: String get() = "$zoom/$x/$y.slim.gz"

    override fun compareTo(other: TileKey): Int {
        if (zoom != other.zoom) return zoom.compareTo(other.zoom)
        if (x != other.x) return x.compareTo(other.x)
        return y.compareTo(other.y)
    }
}

data class QuantizedPoint(val qx: Int, val qy: Int)

data class SlimRoadRecord(
    val wayId: Long,
    val segmentIndex: Int,
    val highwayClass: HighwayClass,
    val onewayMode: OnewayMode,
    val signStyle: RoadSignStyle,
    val forwardLimit: EncodedSpeedLimit,
    val backwardLimit: EncodedSpeedLimit,
    val layer: Int,
    val isBridge: Boolean,
    val isTunnel: Boolean,
    val points: List<QuantizedPoint>
) {
    init {
        require(wayId > 0L) { "wayId must be positive: $wayId" }
        require(segmentIndex in 0..0xFFFF) { "segmentIndex must fit uint16: $segmentIndex" }
        require(layer in MIN_LAYER..MAX_LAYER) { "layer out of range [-5..5]: $layer" }
        require(points.size >= 2) { "Road polyline requires at least 2 points" }
        when (onewayMode) {
            OnewayMode.FORWARD_ONLY -> require(backwardLimit.isUnknown) {
                "FORWARD_ONLY road (wayId=$wayId) must have backwardLimit=UNKNOWN, got $backwardLimit"
            }
            OnewayMode.BACKWARD_ONLY -> require(forwardLimit.isUnknown) {
                "BACKWARD_ONLY road (wayId=$wayId) must have forwardLimit=UNKNOWN, got $forwardLimit"
            }
            OnewayMode.BIDIRECTIONAL -> Unit
        }
        for (p in points) {
            require(p.qx in MIN_QUANT_COORD..MAX_QUANT_COORD && p.qy in MIN_QUANT_COORD..MAX_QUANT_COORD) {
                "Quantized coordinate (${p.qx}, ${p.qy}) out of allowed tile-local envelope [$MIN_QUANT_COORD..$MAX_QUANT_COORD]"
            }
        }
    }

    val hasExplicitLimit: Boolean
        get() = !forwardLimit.isUnknown || !backwardLimit.isUnknown

    fun packFlagsByte(): Int {
        var b = highwayClass.code and 0x0F
        b = b or ((onewayMode.code and 0x03) shl 4)
        b = b or ((signStyle.code and 0x01) shl 6)
        if (hasExplicitLimit) b = b or 0x80
        return b
    }

    fun packLayerHintByte(): Int {
        var b = (layer.coerceIn(MIN_LAYER, MAX_LAYER) - MIN_LAYER) and 0x0F
        if (isBridge) b = b or BRIDGE_BIT
        if (isTunnel) b = b or TUNNEL_BIT
        return b
    }

    companion object {
        const val MIN_LAYER: Int = -5
        const val MAX_LAYER: Int = 5
        const val BRIDGE_BIT: Int = 0x10
        const val TUNNEL_BIT: Int = 0x20
        const val RESERVED_LAYER_MASK: Int = 0xC0

        /**
         * Allowed tile-local quantized coordinate envelope (`[-1.0, 2.0]` tile widths around
         * `[0..32768]`, comfortably covering the capped `0.25`-tile seam overlap while preventing
         * impossible geometry and 32-bit delta overflow).
         */
        const val MIN_QUANT_COORD: Int = -32_768
        const val MAX_QUANT_COORD: Int = 65_536
    }
}

data class SlimTile(
    val tileKey: TileKey,
    val gridSize: Int,
    val roads: List<SlimRoadRecord>,
    val microGrid: List<IntArray>
) {
    init {
        require(gridSize == DEFAULT_GRID_SIZE) { "Expected gridSize=$DEFAULT_GRID_SIZE, got $gridSize" }
        require(microGrid.size == gridSize * gridSize) {
            "Expected ${gridSize * gridSize} micro-grid cells, got ${microGrid.size}"
        }
    }

    companion object {
        const val DEFAULT_ZOOM: Int = 12
        const val DEFAULT_GRID_SIZE: Int = 8
    }
}
