package com.prdpchinna.speedometer.roadlimit.builder.pipeline

import com.prdpchinna.speedometer.roadlimit.builder.model.RegionCatalog
import java.util.Locale

/** Delivery modes ordered from least to most restrictive. */
enum class DeliveryMode(val wireName: String, val restrictivenessRank: Int) {
    /** Fetch active GPS tile plus standard heading-biased / Wi-Fi neighbor prefetches. */
    NORMAL("NORMAL", 0),

    /** Fetch active GPS tile only; suppress all speculative neighbor prefetches. */
    CURRENT_ONLY("CURRENT_ONLY", 1),

    /** Stop new tile and checksum downloads; continue matching eligible cached tiles. */
    CACHE_ONLY("CACHE_ONLY", 2);

    companion object {
        fun parse(raw: String): DeliveryMode = when (raw.trim().uppercase(Locale.ROOT)) {
            "NORMAL" -> NORMAL
            "CURRENT_ONLY" -> CURRENT_ONLY
            "CACHE_ONLY" -> CACHE_ONLY
            else -> throw IllegalArgumentException(
                "Invalid deliveryMode '$raw'. Expected one of: NORMAL, CURRENT_ONLY, CACHE_ONLY."
            )
        }

        fun mostRestrictive(a: DeliveryMode, b: DeliveryMode): DeliveryMode =
            if (a.restrictivenessRank >= b.restrictivenessRank) a else b
    }
}

/** Validators for the optional manifest controls. */
object ManifestControls {

    fun validateDisabledRegions(regions: Collection<String>): List<String> {
        val validIds = RegionCatalog.REGION_GROUPS.keys
        val normalized = LinkedHashSet<String>(regions.size)
        for (raw in regions) {
            val id = raw.trim().lowercase(Locale.ROOT)
            require(id in validIds) {
                "Invalid disabledRegion '$raw'. Expected one of: ${validIds.sorted().joinToString(", ")}."
            }
            normalized += id
        }
        return normalized.sorted()
    }

    fun parseDisabledRegionsArg(raw: String): List<String> {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) {
            "--disabled-regions must not be blank or whitespace-only (omit the flag to preserve live regions, or pass 'none' / --clear-disabled-regions to clear)"
        }
        if (trimmed.equals("none", ignoreCase = true)) {
            return emptyList()
        }
        val rawTokens = trimmed.split(',')
        val tokens = rawTokens.map { it.trim() }
        require(tokens.all { it.isNotEmpty() }) {
            "Invalid --disabled-regions value '$raw' (contains empty comma-separated segment)"
        }
        return validateDisabledRegions(tokens)
    }

    fun parseOptionalDisabledRegionsJson(raw: Any?, fieldName: String = "disabledRegions"): List<String> {
        if (raw == null) return emptyList()
        require(raw is List<*>) {
            "Manifest '$fieldName' must be a JSON array of region IDs, got ${raw::class.simpleName}"
        }
        val items = ArrayList<String>(raw.size)
        for ((idx, item) in raw.withIndex()) {
            require(item is String) {
                "Manifest '$fieldName[$idx]' must be a JSON string, got $item"
            }
            items += item
        }
        return validateDisabledRegions(items)
    }

    fun parseOptionalDeliveryModeJson(raw: Any?, fieldName: String = "deliveryMode"): DeliveryMode {
        if (raw == null) return DeliveryMode.NORMAL
        require(raw is String) {
            "Manifest '$fieldName' must be a JSON string, got $raw"
        }
        return DeliveryMode.parse(raw)
    }
}
