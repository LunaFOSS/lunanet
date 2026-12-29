# Third-party notices

Luna Net uses the [GNU General Public License, version 3 only](LICENSE). The APK includes the [dependency inventory and notices](app/src/main/assets/third-party-notices.txt) and [license texts](app/src/main/assets/licenses/). Open **Settings → About → Open source licenses** to read or search them offline.

## Offline IP details

IP geolocation and network data by [DB-IP.com](https://db-ip.com/). The December 2026 [Country Lite](https://db-ip.com/db/download/ip-to-country-lite) and [ASN Lite](https://db-ip.com/db/download/ip-to-asn-lite) databases are included unchanged under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). The packaged notices include the original download links. The notice check verifies both compressed sources. The Android asset merger expands them to MMDB files in the APK.

## Optional databases

DB-IP offers [Country Lite](https://db-ip.com/db/download/ip-to-country-lite), [ASN Lite](https://db-ip.com/db/download/ip-to-asn-lite) and [City Lite](https://db-ip.com/db/download/ip-to-city-lite) under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Luna Net can download these files from DB-IP.com.

[Ghostery TrackerDB](https://github.com/ghostery/trackerdb) and [DuckDuckGo Tracker Radar](https://github.com/duckduckgo/tracker-radar) are separate optional downloads from their publishers. Both datasets use [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/), which restricts their use to noncommercial purposes. Neither dataset is bundled in the APK. Luna Net creates local indexes of Ghostery’s explicit domain and organization fields and DuckDuckGo’s domain metrics for the selected regional samples. The indexes are excluded from app configuration backups.

The optional **MAC vendors** database comes from the [IEEE Registration Authority](https://standards.ieee.org/products-programs/regauth/). Luna Net indexes the address prefixes and registered organizations from MA-L, MA-M, MA-S and IAB on your device. The APK and configuration backups exclude these lists.

## Port reference

The offline reference uses selected assignments from the [IANA Service Name and Transport Protocol Port Number Registry](https://www.iana.org/assignments/service-names-port-numbers) under [CC0](https://www.iana.org/help/licensing-terms). Luna Net adds short explanations and labels common conventions separately, including [Tailscale](https://tailscale.com/docs/reference/faq/firewall-ports) and [WireGuard](https://www.wireguard.com/quickstart/).

## Offline world map

Made with [Natural Earth](https://www.naturalearthdata.com/). The public domain [1:10m Admin 0 map units, version 5.1.2](https://github.com/nvkelso/natural-earth-vector/blob/v5.1.2/geojson/ne_10m_admin_0_map_units.geojson) are simplified by [tools/traffic_map.py](tools/traffic_map.py) for offline display. The notice check verifies the map in the source tree and APK.

## Offline domain directory

[AdGuard CompaniesDB](https://github.com/AdguardTeam/companiesdb/tree/72a4aef9f035fe9edf17b1dc310aa439a6f202f6), December 21, 2026, includes data from [WhoTracks.Me](https://www.ghostery.com/whotracksme/). The original data and Luna Net’s [adapted index](engine/domain_catalog.tsv) use [CC BY-SA 4.0](app/src/main/assets/licenses/companiesdb.txt). The index joins the domain, category, company and service fields from the two JSON files, normalizes labels, distinguishes the two eBay entries and omits unused fields. The last column selects a WhoTracks.Me page where the hostname and page identifier match the public directory. The Go engine embeds it for both Android architectures.

To refresh the index and license, run `python3 tools/domain_catalog.py /path/to/companiesdb /path/to/sitemap.json` on a checkout of the linked revision and a local copy of the [WhoTracks.Me sitemap](https://www.ghostery.com/whotracksme/sitemap.json). The available links may change with the sitemap. When refreshing, review category and company identifiers referenced by rules before updating the pinned hashes. The generator and app build work offline.

## Android

The release inventory includes AndroidX, Jetpack Compose, Material 3 and icons, Kotlin and its runtime libraries, annotations, Guava ListenableFuture and platform metadata. These components use Apache-2.0. The packaged inventory lists their Maven coordinates, including transitive dependencies. R8 may remove unused code.

| Component | Version | Source |
| --- | --- | --- |
| AndroidX | Compose 1.12.0, Material 3 1.4.0, icons 1.7.8, Activity 1.11.0, Core 1.17.0, Emoji2 1.4.0, Graphics Path 1.0.1 (including its native library) | [AndroidX](https://android.googlesource.com/platform/frameworks/support/) |
| Kotlin standard library and annotations | 2.2.10 and 23.0.0 | [Kotlin](https://github.com/JetBrains/kotlin), [Java annotations](https://github.com/JetBrains/java-annotations) |
| Coroutines and serialization | 1.10.2 and 1.7.3 | [Coroutines](https://github.com/Kotlin/kotlinx.coroutines), [Serialization](https://github.com/Kotlin/kotlinx.serialization) |
| Guava ListenableFuture and JSpecify | 1.0 and 1.0.0 | [ListenableFuture](https://repo.maven.apache.org/maven2/com/google/guava/listenablefuture/1.0/), [JSpecify](https://github.com/jspecify/jspecify) |

The interface uses the [Material Icons](https://developers.google.com/fonts/docs/material_icons) distributed in the Compose icon artifacts and platform fonts. The launcher artwork is defined in [drawable resources](app/src/main/res/drawable). No standalone font files are bundled.

The Gradle wrapper retains its script headers and embedded license. Build and test tools are outside the APK runtime inventory.

## Native engine

The [Android build](engine/android.sh) links the engine into `liblunanet.so`. Its two targets use the same [feature tags](engine/tags). The packaged inventory lists the union of imported modules across both targets, with exact versions from [go.mod](engine/go.mod) and the module cache. The Go standard library and modules retain their own licenses and patent grants.

| Component | License | Source |
| --- | --- | --- |
| Go runtime and standard library, golang.org/x packages | BSD-3-Clause and component notices | [Go](https://go.dev/), [Go subrepositories](https://go.googlesource.com/) |
| Go's x86-64 memory copy routine, derived from Inferno | MIT | [Go runtime](https://go.dev/src/runtime/memmove_amd64.s) |
| Generated fiat-crypto routines in Go and Edwards25519 | BSD component notices | [fiat-crypto](https://github.com/mit-plv/fiat-crypto) |
| Unicode tables used in Go and its subrepositories | [Unicode-3.0](app/src/main/assets/licenses/Unicode-3.0.txt) | [Unicode](https://www.unicode.org/license.txt) |
| Public Suffix List used to generate Go's public suffix tables | [MPL-2.0](app/src/main/assets/licenses/MPL-2.0.txt) | [Source list](https://github.com/publicsuffix/list/blob/d6c92f1bbb7433e5db7b8405c25d4035fb8ff376/public_suffix_list.dat), [Go table generator](https://pkg.go.dev/golang.org/x/net/publicsuffix) |
| Tailscale tsnet, peer credentials | BSD-3-Clause | [Tailscale v1.106.7](https://github.com/tailscale/tailscale/tree/v1.106.7), [peercred](https://github.com/tailscale/peercred) |
| WireGuard userspace client, Tailscale's WireGuard fork | MIT | [WireGuard](https://git.zx2c4.com/wireguard-go/), [Tailscale fork](https://github.com/tailscale/wireguard-go) |
| gVisor network stack | Apache-2.0 with additional MIT and BSD terms | [gVisor](https://github.com/google/gvisor) |
| DNS over QUIC | MIT | [quic-go v0.67.0](https://github.com/quic-go/quic-go/tree/v0.67.0) |
| QUIC server name detection | MIT | [wzshiming/sni v0.0.10](https://github.com/wzshiming/sni/tree/v0.0.10) |
| Groupcache, B-tree, go4 memory helpers | Apache-2.0 | [Groupcache](https://github.com/golang/groupcache), [B-tree](https://github.com/google/btree), [mem](https://pkg.go.dev/go4.org/mem) |
| IP sets, Go JSON, Edwards25519 and Ed25519 consensus verification | BSD-3-Clause and component notices | [netipx](https://pkg.go.dev/go4.org/netipx), [JSON](https://github.com/go-json-experiment/json), [Edwards25519](https://pkg.go.dev/filippo.io/edwards25519), [Ed25519 consensus](https://github.com/hdevalence/ed25519consensus) |
| CBOR, routing tables, sockets and half-precision numbers | MIT | [CBOR](https://github.com/fxamacker/cbor), [bart](https://github.com/gaissmai/bart), [socket](https://github.com/mdlayher/socket), [float16](https://github.com/x448/float16) |
| Zstandard, Snappy reference and xxHash | BSD-3-Clause and MIT | [compress](https://github.com/klauspost/compress) |

## Updating the inventory

After changing dependencies, build tags or Android targets, run the following from the project root with Go, Python 3 and the Android build tools available.

```sh
./gradlew :app:assembleRelease
python3 tools/notices.py
./gradlew :app:assembleRelease
python3 tools/notices.py --check --apk app/build/outputs/apk/release/app-release-unsigned.apk
```

The first build writes `app/build/outputs/sdk-dependencies/release/sdkDependencies.txt` and populates the Go module cache. The script runs offline, reads those inputs and collects the selected Go modules' license files. It groups identical terms and includes Apache-2.0 once. Review changed artifacts for new licenses, nested source notices and attributions, and update both the table and generator as needed.

The second build packages the resulting assets. The final check compares the licenses, notices, map and both expanded IP databases against the APK. It also checks each native library for the domain index and compares its embedded Go module versions with the dependencies selected for that architecture. Use the filename produced by your build. Omit `--apk` to check source assets alone.
