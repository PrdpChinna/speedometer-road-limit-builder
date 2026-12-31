# Speedometer road speed limit tile builder

Build zoom 12 road tiles from OpenStreetMap extracts with this standalone Kotlin/JVM command-line tool. Each [SLIM v1](SPEC_SLIM_V1.md) tile contains road geometry, directional speed limits and a spatial index. Roads with unknown limits retain their geometry.

## Build and test

Use JDK 25 and the included Gradle wrapper. The builder runs without an Android SDK or native libraries.

On Linux or macOS, run these commands from the repository root.

```bash
sh ./gradlew test installDist
builder=./build/install/road-limit-builder/bin/road-limit-builder
"$builder" inspect-tile --tile src/test/resources/golden/edge-cases-12-655-1583.slim.gz
```

On Windows, use PowerShell.

```powershell
.\gradlew.bat test installDist
$builder = '.\build\install\road-limit-builder\bin\road-limit-builder.bat'
& $builder inspect-tile --tile src/test/resources/golden/edge-cases-12-655-1583.slim.gz
```

The included [test tiles](src/test/resources/golden/) are synthetic. Inspecting one prints the tile coordinates, checksum and road counts without downloading map data.

## Build a local dataset

The following Bash example lists the available US extracts, downloads Delaware from Geofabrik, builds the tiles and checks the result. It needs internet access and local disk space. No publishing credentials are required.

```bash
"$builder" list-extracts --preset us
"$builder" download --extract us-delaware --out-dir ./work
"$builder" build-extract --extract-id us-delaware --pbf ./work/us-delaware.osm.pbf --out-dir ./work/built/us-delaware
"$builder" merge-release --extracts-root ./work/built --out-dir ./out --release 2027-01
"$builder" verify-release-bundle --release-root ./out --release 2027-01
```

Use the same dataset label (`YYYY-MM` or `YYYY-MM-rN`) for building and verification. To merge adjacent extracts, build each into its own subdirectory under `work/built/` before running `merge-release`.

| Output | Contents |
| --- | --- |
| `out/v1/manifest.json` | Dataset location and coverage |
| `out/v1/2027-01/tiles/12/` | Compressed tiles organized by x and y coordinates |
| `out/v1/2027-01/checksums/` | Regional and combined SHA-256 indexes |
| `out/audit/` | Build reports in JSON and Markdown |

For a PBF you already have, use `build-extract` followed by `merge-release`. Run `"$builder" --help` for the available options.

## Input and interpretation

- Use node-referenced `.osm.pbf` files with raw or zlib-compressed blobs. The reader does not support lz4, zstd or files that provide way coordinates only through `LocationsOnWays`.
- The extract's country affects sign style and speed interpretation. By default, bare numbers in US and UK speed tags are treated as unknown. For cross-border data, `merge-release` accepts `--country-boundaries` with a GeoJSON file.
- The builder interprets `maxspeed=none` as unlimited only on German motorway and trunk roads. Elsewhere it records an unknown limit.

## GitHub Actions

The [manual build workflow](.github/workflows/fallback-matrix-build.yml) builds extracts in parallel, merges the results and verifies the tiles. It produces a tar archive, a checksum file and a build provenance attestation.

## Licenses and attribution

The builder source is distributed under the [Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for attribution and fixture provenance.

Road speed limit data © OpenStreetMap contributors. The OpenStreetMap-derived tile dataset is a derivative database under [ODbL 1.0](https://opendatacommons.org/licenses/odbl/). See the [dataset notice](ODbL-1.0-NOTICE.txt) for the archive contents and data attribution.
