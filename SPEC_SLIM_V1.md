# SLIM v1 — Compact Binary Road Speed Limit Tile Specification

- **Status:** Frozen wire layout for `formatVersion = 1`
- **Codec:** `SlimTileCodec`
- **Dataset License:** Open Database License (**ODbL 1.0**) — Derivative Database built from OpenStreetMap (`© OpenStreetMap contributors`)

## 1. Transport & HTTP Headers

Each tile is a GZIP-compressed binary file named `<zoom>/<x>/<y>.slim.gz` (for Web Mercator Slippy grid zoom `12`):

- **HTTP `Content-Type`:** `application/octet-stream` for `.slim.gz` tiles; `text/plain; charset=utf-8` for checksum indexes; `application/json; charset=utf-8` for `/v1/manifest.json`.
- **HTTP `Content-Encoding`:** **MUST NOT BE SET** on `.slim.gz` tile responses (no `Content-Encoding: gzip` header). Android's `HttpsURLConnection` transparently decompresses `Content-Encoding: gzip` and strips `Content-Length`, which would break client-side SHA-256 verification over the `.slim.gz` payload and double-inflate cached disk bytes.
- **HTTP caching:** Use `Cache-Control: no-store` for the mutable manifest. For authenticated tile and checksum responses, use `Cache-Control: private, no-store`.
- **GZIP header determinism:** Bytes `4..7` (`MTIME`) are zeroed and byte `9` (`OS`) is fixed to `0x03`, making `.slim.gz` output byte-identical **for a given JDK/zlib build** across Windows and Linux. Cross-JDK canonical equality is defined over the **uncompressed `SLIM v1` payload** (which is strictly deterministic independent of zlib version).

## 2. Partitioning, Seam Overlap & Coordinate Quantization

- **Tile grid:** Web Mercator Slippy tiles at `zoom = 12` (`0 <= x <= 4095`, `0 <= y <= 4095`).
- **Seam overlap:** Every tile includes road geometry clipped to `100 m` outside each edge (`[-margin, 1 + margin]` in conformal tile-local Mercator coordinates, where `margin = 100.0 / (40_075_016.68557849 / 4096 * cos(lat))`).
- **Simplification:** Metric Douglas-Peucker at `4.0 m` tolerance. Way endpoints, shared OSM junction nodes (`refCount >= 2` across drivable ways), and tile-boundary clip vertices are strictly pinned and never dropped or shifted.
- **Quantization:** Tile-local coordinates `(u, v)` map to 32-bit signed integers via `QUANT_SCALE = 32768`:
  - `qx = round(u * 32768)`, `qy = round(v * 32768)`
  - Interior `[0.0, 1.0]` maps to `[0, 32768]` (`~0.23 m` resolution at `40°N`); seam overlap extends smoothly into negative values (`< 0`) and `> 32768`.
  - Inverse: `wx = tileX + qx / 32768.0`, `wy = tileY + qy / 32768.0`.

## 3. Uncompressed Binary Layout

Multi-byte fixed integers are **Big-Endian**. Variable-length integers use canonical LEB128:
- `uvarint32` / `uvarint64`: standard unsigned LEB128 (7 payload bits/byte, MSB continuation bit). Decoders MUST reject terminal-byte overflow (5th byte `> 0x0F` for 32-bit, 10th byte `> 0x01` for 64-bit) and non-canonical overlong zero-padded encodings (`b == 0` at `shift > 0`).
- `svarint32`: ZigZag-encoded `(v << 1) ^ (v >> 31)` written as canonical `uvarint32`.

### 3.1 Fixed Header (16 bytes)

| Offset | Type | Value / Meaning |
| ---: | --- | --- |
| `0..3` | `byte[4]` | ASCII `"SLIM"` (`0x53 0x4C 0x49 0x4D`) |
| `4` | `uint8` | `formatVersion = 1` |
| `5` | `uint8` | `zoom = 12` |
| `6` | `uint8` | `gridSize = 8` (`8 × 8 = 64` spatial cells) |
| `7` | `uint8` | `headerFlags = 0` (v1 readers MUST reject non-zero values) |
| `8..9` | `uint16 BE` | `tileX` (`0..4095`) |
| `10..11` | `uint16 BE` | `tileY` (`0..4095`) |
| `12..15` | `uint32 BE` | `roadCount` (`0..250_000`) |

### 3.2 Road Records (`roadCount` records)

Records are sorted strictly ascending and unique by `(wayId, segmentIndex)`. Both encoders and decoders MUST enforce this ordering.

| Field | Wire Type | Semantics |
| --- | --- | --- |
| `wayId` | `uvarint64` | Positive OSM way ID (`>= 1`) |
| `segmentIndex` | `uint16 BE` | Disambiguates clipped sub-polylines of the same `wayId` within a tile (`0, 1, ...`) |
| `flags` | `uint8` | Bit-packed road metadata (below) |
| `forwardLimitRaw` | `uint16 BE` | Speed limit traveling `points[0] -> points[last]` |
| `backwardLimitRaw` | `uint16 BE` | Speed limit traveling `points[last] -> points[0]` |
| `layerHint` | `uint8` | Layer `-5..+5` and bridge/tunnel flags (below) |
| `pointCount` | `uvarint32` | Vertex count (`2..65_535`) |
| `qx0`, `qy0` | `svarint32 × 2` | First quantized coordinate |
| `dx`, `dy` | `svarint32 × 2` (× `pointCount - 1`) | Quantized deltas relative to previous point |

#### `flags` Byte Bit Layout
- Bits `0..3`: `highwayClass`:
  - `0=motorway`, `1=motorway_link`, `2=trunk`, `3=trunk_link`, `4=primary`, `5=primary_link`, `6=secondary`, `7=secondary_link`, `8=tertiary`, `9=tertiary_link`, `10=unclassified`, `11=residential`, `12=living_street`
  - Retained traversable `highway=service` roads (excluding `service=driveway|parking_aisle|drive-through|emergency_access` and `area=yes` polygons) are encoded as `11=residential` with `0x0000` (`UNKNOWN`) limits so they compete with adjacent roads at local speeds without bumping the wire format.
- Bits `4..5`: `onewayMode`:
  - `0=BIDIRECTIONAL` (`no`, absent, `reversible`, `alternating`)
  - `1=FORWARD_ONLY` (`yes`/`true`/`1`, or implicit on `motorway` / `roundabout`)
  - `2=BACKWARD_ONLY` (`-1`/`reverse`; legal limit is stored in `backwardLimitRaw` and `forwardLimitRaw = 0`)
- Bit `6`: `signStyle`: `0=VIENNA_CIRCLE`, `1=MUTCD_RECTANGLE`
- Bit `7`: `hasExplicitLimit`: `1` iff `forwardLimitRaw != 0 || backwardLimitRaw != 0`

#### `forwardLimitRaw` / `backwardLimitRaw` (`uint16`)
- `0x0000`: `UNKNOWN` (untagged road, retained `highway=service` geometry, direction affected by an unevaluated conditional car speed tag, or non-explicit tag)
- `0xFFFF`: `UNLIMITED` (`maxspeed=none` strictly on `DE` `motorway`/`trunk`; `maxspeed=none` on other road classes or outside `DE` is encoded as `0x0000` `UNKNOWN`)
- Otherwise:
  - Bit `15` (`0x8000`): unit (`0 = km/h`, `1 = mph`)
  - Bits `0..14`: positive integer limit (`1..250` for `km/h`, `1..150` for `mph`)

#### `layerHint` Byte Bit Layout
- Bits `0..3`: `(layer + 5)` where `layer ∈ [-5, +5]` → encoded `0..10` (`layer = 0` encodes as `5`)
- Bit `4` (`0x10`): `isBridge`
- Bit `5` (`0x20`): `isTunnel`
- Bits `6..7`: reserved (`0`; v1 decoders MUST reject non-zero values)

### 3.3 `8 × 8` Spatial Micro-Grid Index (64 cells)

Written immediately after the final road record in row-major order (`cellId = row * 8 + col`, `col, row ∈ 0..7`). Perimeter cells (`col ∈ {0, 7}` or `row ∈ {0, 7}`) extend outward to cover the `100 m` seam overlap. Every cell intersected by any edge of a road segment includes that segment's `0`-based index in strictly ascending order:

- `entryCount: uvarint32`
- First index `idx[0]: uvarint32` (when `entryCount > 0`)
- Remaining `entryCount - 1` strictly positive deltas `idx[i] - idx[i - 1]: uvarint32`

No trailing bytes are allowed after cell `63`.

## 4. Defensive Decoder Caps & Error Contract

Both the builder verifier (`SlimTileCodec`) and the Android decoder (`RoadTileCodec`) enforce:
- `MAX_COMPRESSED_BYTES = 2 MiB`
- `MAX_DECOMPRESSED_BYTES = 16 MiB` (streaming gunzip stops immediately on overflow)
- `MAX_ROADS_PER_TILE = 250_000`
- `MAX_POINTS_PER_ROAD = 65_535`
- Strictly ascending unique `(wayId, segmentIndex)` order and canonical LEB128 varints.
- **Error mapping:** `SlimTileCodec.decodeGzipped` / `decodeUncompressed` wrap all gzip `IOException` / `ZipException` / `EOFException` and structural validation errors into `IllegalArgumentException`. Android's `RoadTileCodec` MUST catch all gzip/IO/format exceptions and surface `RoadLimitUnavailableReason.DECODE_ERROR` (evicting the corrupt cached tile for clean retry).

## 5. Manifest (`/v1/manifest.json`), Immutable Dataset Manifest, Checksums & Tile Layouts

`/v1/manifest.json` declares `format`, `formatVersion = 1`, `release` (`YYYY-MM` or `YYYY-MM-rN`), `generatedAtUtc`, `tileZoom = 12`, `minAppVersion`, `betaKillSwitch`, optional `disabledRegions` (sorted subset of `["us", "canada", "europe", "oceania", "india"]`, defaulting to `[]`), optional `deliveryMode` (`"NORMAL"` | `"CURRENT_ONLY"` | `"CACHE_ONLY"`, defaulting to `"NORMAL"`), optional monotonic `controlRevision` (`>= 1`, incremented on every emergency control update so clients order same-release edits independently of tile releases), `tileLayout`, `tileUrlTemplate`, `combinedChecksumIndexPath`, `combinedChecksumIndexSha256`, ODbL metadata (`license`, `licenseUrl`, `attribution`, `derivativeDatabaseUrl`), and `regions[]`.

- **Immutable `dataset-manifest.json` (ODbL §4.7.b Archives):** Each release also emits `v1/<release>/dataset-manifest.json` (`format = "com.prdpchinna.speedometer.roadlimit.dataset"`) containing strictly immutable corpus metadata (omitting live operational controls `betaKillSwitch`, `disabledRegions`, `minAppVersion`, `deliveryMode`, and `controlRevision`) for unrestricted archival distribution alongside regional `tiles-<region>.tar` bundles, `release-claim.json`, checksum indexes, `ODbL-1.0-NOTICE.txt`, `SPEC_SLIM_V1.md`, and `ARCHIVE-SHA256SUMS.txt`.

- **Checksums:** Regional checksum indexes live at `/v1/<release>/checksums/<regionGroup>.sha256` (plus combined `/v1/<release>/checksums/index.sha256`) using pure GNU `sha256sum` format: `<64-hex-sha256>  12/<x>/<y>.slim.gz`.
- **Coverage bitset:** Each region entry includes `tileBounds` (`z12`) plus a `coverageZoom = 8` packed bitset (`coverageBounds` + `coverageBitsetBase64`, LSB-first row-major) so clients immediately resolve tiles outside covered regions to `NO_COVERAGE` with zero HTTP requests.
- **Supported tile layouts (`tileLayout`):**
  1. **`release`** uses `/v1/{release}/tiles/{z}/{x}/{y}.slim.gz`. The client can resolve a tile directly from its coordinates and the release tag.
  2. **`content-addressed`** uses `/v1/objects/{sha256Prefix2}/{sha256}.slim.gz`. Look up `12/<x>/<y>.slim.gz` in the checksum index and use the first two hexadecimal characters of the digest for `sha256Prefix2`.
