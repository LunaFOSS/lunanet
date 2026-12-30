# Luna Net

Luna Net is an Android VPN client, firewall and traffic monitor. Use WireGuard and Tailscale together, choose a route for each app or destination, and see which rules handled a connection.

[Download an APK](https://github.com/LunaFOSS/lunanet/releases) · [User guide](GUIDE.md) · [Traffic protections](PROTECTIONS.md) · [Build from source](#build-and-verify) · [Contribute](CONTRIBUTING.md)

<p align="center">
  <a href=".github/images/home.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/home.png">
    <img src=".github/images/home.png" width="32%" alt="Home shows WireGuard and Tailscale connected and a live graph of download and upload speeds"></picture></a>
  <a href=".github/images/rules.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/rules.png">
    <img src=".github/images/rules.png" width="32%" alt="Rules block trackers, route music through Zürich and keep printer traffic on the local network"></picture></a>
  <a href=".github/images/history.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/history.png">
    <img src=".github/images/history.png" width="32%" alt="Activity lists open connections, DNS answers and blocked requests by app"></picture></a>
</p>

*Screenshots use sample data. Select any image to see it full size.*

## Get started

Luna Net supports **Android 10 or later** on arm64 and x86_64. It uses Android’s VPN interface in every mode, including Firewall only. Starting it can replace another VPN app in the same Android profile.

1. Install `LunaNet-<version>.apk` from [GitHub Releases](https://github.com/LunaFOSS/lunanet/releases). Each release includes a SHA-256 checksum and a signing certificate report.
2. On **Home**, choose a mode below. Tap **Mode** to reopen the choices. Follow the prompts in the status panel to add any servers or accounts you need.
3. Start Luna Net from the same panel and approve Android’s VPN request. Open **Activity** to check the route and DNS used by your apps. Tap the status panel again to stop.

| Mode | What it does |
| --- | --- |
| Firewall only | Filters and monitors traffic over your regular internet connection. |
| VPN | Sends internet traffic through a WireGuard server. Import a `.conf` file or a ZIP from your provider or server administrator. |
| Tailscale | Connects to your private devices and shared subnets. Sign in through your browser. Choose how to handle other traffic. |
| VPN + Tailscale | Uses WireGuard for the internet and Tailscale for private devices. |
| Custom | Keeps your own combination of default route, DNS and backups. |

To use several servers at once, turn them on in **Network** and add [rules](GUIDE.md#rules) for the traffic each one should handle. Save a [named WireGuard chain](GUIDE.md#wireguard-chains) alongside the individual servers, or set extra servers to [connect on demand](GUIDE.md#when-to-connect-a-vpn). You can also [choose a Tailscale exit node](GUIDE.md#tailscale-exit-nodes). Luna Net does not provide VPN service or commercial VPN accounts.

**Switching from a differently signed build?** Android requires the same signing certificate for an in-place update. Before uninstalling, [export your settings](GUIDE.md#privacy-and-storage) and keep any activity you need separately. Uninstalling erases local data. Restored Tailscale accounts require a new sign-in.

## Control and inspect traffic

### Connections and saved devices

<p align="center">
  <a href=".github/images/network.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/network.png">
    <img src=".github/images/network.png" width="32%" alt="Network shows the default VPN, fallback, DNS and connected servers"></picture></a>
  <a href=".github/images/wireguard-chain.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/wireguard-chain.png">
    <img src=".github/images/wireguard-chain.png" width="32%" alt="A three-hop WireGuard chain enters in Toronto, passes through London and exits in Amsterdam"></picture></a>
  <a href=".github/images/saved-device.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/saved-device.png">
    <img src=".github/images/saved-device.png" width="32%" alt="A file server uses the local network for SMB, with Tailscale as its backup"></picture></a>
</p>

- **Network** sets the default route, DNS, private networks and what happens if a connection fails. [Keep a fixed WireGuard server](GUIDE.md#wireguard-server-selection), choose by performance, balance new connections or rotate servers per app. Give a [private device](GUIDE.md#saved-devices-and-services) one address for local access at home and Tailscale or WireGuard away. Separate devices can share the same private IP on different networks. Switch between [profiles](GUIDE.md#profiles) manually or by network and schedule.
- **[Trusted networks](GUIDE.md#trusted-networks)** in Settings let rules, profiles and devices recognize the same Wi-Fi names, access points, gateways and subnets. Enable [background Wi-Fi name access](GUIDE.md#android-permissions) to keep matching while using other apps.
- **[Automations](GUIDE.md#automations)** temporarily switch profiles, change VPNs, toggle rules or mute Activity notifications based on app, device and network conditions. Check priority and timers in Settings.
- **[Configuration history](GUIDE.md#configuration-history)** in Settings keeps encrypted network snapshots. Compare versions, preview their effect on recorded traffic and restore a single rule, group, profile or entire setup.

### Rules and DNS

- **Rules** can combine apps, websites, IP ranges, network operators, ports, protocols and device conditions. Customize [server selection](GUIDE.md#wireguard-server-selection) for one rule or use the current default as its backup. Give a service [different addresses at home and away](GUIDE.md#local-dns-answers), [import a hosts file](GUIDE.md#import-a-hosts-file) or set [global protections](GUIDE.md#global-protections) across profiles. [Preview a change](GUIDE.md#preview-a-rule-change) against recorded activity or have the [interactive firewall](GUIDE.md#interactive-firewall) ask about unfamiliar traffic.
- **[Bandwidth and priority](GUIDE.md#bandwidth-and-priority)** lets you share an upload or download limit across apps, destinations or VPNs. Favor a call over a background transfer, or use [another app’s activity](GUIDE.md#check-another-apps-activity) as a condition.
- Choose [DNS servers](GUIDE.md#dns-servers-and-backup) for plain DNS, TLS, HTTPS and QUIC. Choose a route and backup, [compare answers](GUIDE.md#compare-dns-servers) or [isolate DNS matches by app](GUIDE.md#dns-cache).
- **[DNS answer protection](GUIDE.md#dns-answer-protection)** can warn or block when an alias matches a filter list or a DNS server returns a private address. Review the answer in Activity and allow a specific name temporarily.

### Activity and packet inspection

<p align="center">
  <a href=".github/images/data-usage.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/data-usage.png">
    <img src=".github/images/data-usage.png" width="32%" alt="Data usage ranks apps by bytes transferred, with filters for Wi-Fi and mobile data"></picture></a>
  <a href=".github/images/activity.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/activity.png">
    <img src=".github/images/activity.png" width="32%" alt="Traffic by country shows a world map and transfer totals for each country"></picture></a>
  <a href=".github/images/packet-bytes.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/packet-bytes.png">
    <img src=".github/images/packet-bytes.png" width="32%" alt="The packet viewer highlights an HTTP response in hexadecimal and text"></picture></a>
</p>

- **Activity** shows DNS lookups alongside open, completed and blocked connections. Check [direct traffic and DNS routes](GUIDE.md#direct-traffic-and-dns-routes), follow a [DNS answer to a connection](GUIDE.md#linked-activity), [inspect packets](CAPTURE_COMPARISON.md#packet-fields-and-tcp-analysis) or [set an alert](GUIDE.md#saved-views-and-alerts).
- **[Data budgets](GUIDE.md#data-budgets)** in Activity let you share a limit across apps, get a warning or stop matching transfers. [App traffic rules](GUIDE.md#app-traffic-rules) can route or block new requests based on an app’s uploads, downloads or connection count.
- Tap an app icon for its [network report](GUIDE.md#network-reports), or open **History → ⋮ → [Traffic by country](GUIDE.md#ip-locations)** to explore the map.
- **[Capture files](GUIDE.md#capture-files)** in Tools lets you open and compare PCAP and PCAPNG files without starting the VPN.

### Network tools

<p align="center">
  <a href=".github/images/wifi-analyzer.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/wifi-analyzer.png">
    <img src=".github/images/wifi-analyzer.png" width="32%" alt="Wi-Fi analyzer plots overlapping 2.4 GHz networks and highlights the connected access point on channel 6"></picture></a>
  <a href=".github/images/cellular-analyzer.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/cellular-analyzer.png">
    <img src=".github/images/cellular-analyzer.png" width="32%" alt="Cellular history compares LTE and 5G signal strength across a change of serving cell"></picture></a>
  <a href=".github/images/website-check.png"><picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/images/dark/website-check.png">
    <img src=".github/images/website-check.png" width="32%" alt="Website results show the route, certificate status and time spent on DNS, TCP, TLS and the response"></picture></a>
</p>

- **[Wi-Fi analyzer](GUIDE.md#wi-fi-analyzer)** in Tools compares nearby channels and follows signal strength, roaming and network changes. Use the [subnet calculator](GUIDE.md#tools-and-external-requests) to check IPv4 and IPv6 ranges and overlaps offline.
- **[Cellular analyzer](GUIDE.md#cellular-analyzer)** follows mobile signal strength and serving cell changes. Check bands and frequencies, or compare active SIMs even while using Wi-Fi.
- **[Website check](GUIDE.md#website-check)** inspects TLS certificates, response headers, redirects and timing on a chosen connection. [Compare DNS servers](GUIDE.md#compare-dns-servers) to follow changes in answers and record lifetimes.
- **[Test connection](GUIDE.md#test-connection)** in Tools checks a TCP service on a chosen route. Compare IPv4 and IPv6, graph repeat attempts or start from a saved service or Activity record.
- **[IP and ASN explorer](GUIDE.md#ip-and-asn-explorer)** connects offline network ranges and operator information to the apps and domains in your Activity.
- **[Local services](GUIDE.md#local-services)** finds advertised services on Wi-Fi and Ethernet on Android 13 and newer. Save a device and [wake it](GUIDE.md#wake-on-lan) on its LAN or through an optional Tailscale relay. Use the [offline references](GUIDE.md#mac-vendor-lookup-and-port-reference) for MAC vendors and common ports.
- **Tools** lets you [audit a profile](GUIDE.md#protection-audit), [simulate failures](GUIDE.md#simulate-failures) locally and [check an exit route](GUIDE.md#check-public-ip) with external services. It also includes network details, DNS and WHOIS lookups, [offline databases](GUIDE.md#offline-databases) and packet recording.

## Privacy and protection

Android’s VPN icon means Luna Net is handling traffic. Direct routes still use regular internet. To keep apps offline during interruptions, enable **Always-on VPN** and **Block connections without VPN** in Android. Review [the profile and DNS checklist](GUIDE.md#leak-protection) separately. [Traffic protections](PROTECTIONS.md) covers startup, network changes, failures and exceptions.

Luna Net forwards IPv4 and IPv6 TCP and UDP. A website rule needs a name the engine can identify in time. Encrypted DNS, hidden names and shared addresses can limit matching. See [website rules](GUIDE.md#website-rules) and [Android limits](GUIDE.md#android-limits).

**Saving new activity is off by default.** You can still inspect the current session, including captured bytes. Temporary data can use encrypted disk space with a key kept in memory. Settings and retained activity use app-private storage protected by Android Keystore. [Pausing, cleanup and deletion](GUIDE.md#saving-and-clearing) are separate controls. Enabled budgets and app traffic rules keep their own encrypted counters while saving is paused. Explicit [bookmarks](GUIDE.md#bookmarks-and-investigations) keep an independent encrypted copy until you remove them. Traffic exports are unencrypted and can contain sensitive content.

There are no analytics or crash uploads. Tunnel software contacts its endpoints and coordination services. See [Android permissions](GUIDE.md#android-permissions) and [optional lookups and updates](GUIDE.md#tools-and-external-requests) for what each feature uses.

## Build and verify

Use Linux or macOS with JDK 25, the Go version in [engine/go.mod](engine/go.mod), a C compiler, Bash, Python 3, `jq` and `sha256sum`. Install Android SDK Platform 37, Build Tools 36.0.0, platform tools and the NDK version in [app/build.gradle.kts](app/build.gradle.kts). Set `ANDROID_HOME` to the SDK directory. The first build downloads dependencies.

```sh
bash .github/scripts/check-engine.sh
./gradlew :check :app:assembleDebug :app:assembleRelease -PsignReleaseWithDebugKey=false
python3 tools/notices.py --check --apk app/build/outputs/apk/release/app-release-unsigned.apk
bash .github/scripts/release-apk.sh check app/build/outputs/apk/release app/build/outputs/mapping/release/mapping.txt
```

Install the debug build on a test device with `adb install -r app/build/outputs/apk/debug/app-debug.apk`. Gradle produces an unsigned, optimized release by default. See [Contributing](CONTRIBUTING.md) for focused tests, local signing and draft releases, [Android validation](DEVICE_TESTS.md) for device checks and [AGENTS.md](AGENTS.md) for the architecture.

## License

Luna Net is licensed under [GPL-3.0-only](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md) for dependencies, the [AdGuard domain directory](https://github.com/AdguardTeam/companiesdb) and IP location and network data by [DB-IP.com](https://db-ip.com/).
