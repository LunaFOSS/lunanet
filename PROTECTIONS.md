# How Luna Net protects your traffic

**Android’s VPN icon doesn’t tell you which route an app is using.** In Firewall only mode, for example, Luna Net filters traffic and sends it over regular Wi-Fi or mobile data.

Start with the [leak protection checklist](GUIDE.md#leak-protection). To keep a few apps outside your VPN, leave **Block traffic outside the VPN** off and use [rules](GUIDE.md#rules) for those exceptions. You can keep both Android VPN switches on.

## Startup, updates and interruptions

In **Activity**, open a blocked record to see whether Luna Net was starting, restoring its VPN interface or responding to a service error. During those gaps Luna Net blocks all traffic until a profile is ready. The record keeps the reason in effect at the time of the request. A profile that deliberately blocks unmatched traffic has its own explanation.

| What happens | What protects your traffic |
| --- | --- |
| The phone boots or Luna Net’s process stops | **Always-on VPN** asks Android to start the service. **Block connections without VPN** keeps covered apps offline while Android has no VPN for them. Without that second switch, apps can go online before Luna Net starts. |
| Luna Net starts | As soon as Android grants the VPN interface, Luna Net blocks IPv4, IPv6 and DNS while loading your profile. It applies the profile on the same interface. If the settings can’t be loaded or applied, traffic stays blocked on that interface. |
| Android installs an update | If Luna Net was running, it tries to resume. Android’s block setting covers the gap while the old process is gone. A deliberate stop disarms update recovery. |
| The VPN interface stops working | Luna Net tries to establish a blocking replacement before resuming the profile, even during a large history write. It stops if permission was revoked or another VPN took over. |
| You switch between Wi-Fi and mobile data | When Luna Net detects a new underlying network, it cancels pending attempts, closes existing flows and clears cached DNS associations. Apps may need to reconnect. |

**Settings → Stay protected** shows Android’s switches separately from the active profile’s default and backup. Luna Net can check them only while its VPN service is running. **Unknown** means Luna Net has no current reading. Use **Open Android VPN settings** to check directly. See [Android’s VPN guide](https://developer.android.com/develop/connectivity/vpn#always-on) and the [GrapheneOS VPN FAQ](https://grapheneos.org/faq#vpn).

## If a tunnel fails

Suppose WireGuard handles public sites and Tailscale handles your home server. If WireGuard goes down and you chose **Block until available**, public connections using that tunnel fail. The home server can still work over Tailscale. An established session never moves silently to another connection.

- **Backups apply to the selected route.** Check the profile’s **If it fails** setting and each route rule’s **If that fails** setting. A provider or folder can try other selected WireGuard servers in that group. A tunnel must support the destination’s IP version and include it in its allowed routes.
- **A direct backup permits real traffic outside the tunnel.** For UDP, Luna Net can prefer a backup when an always-connected WireGuard server has no recent handshake with the relevant peer. An unanswered UDP packet is never replayed on another route.
- **Block traffic outside the VPN** overrides direct and local routes, including direct backups and direct DNS. It still permits private addresses reached inside a tunnel. A rule whose primary route is direct gets blocked outright, even if it has a Tailscale backup.
- **Block unidentified apps** rejects requests when Android can’t identify the sender. This can also interrupt system DNS lookups.

### On-demand WireGuard

A [sleeping VPN](GUIDE.md#when-to-connect-a-vpn) reserves its address ranges for conflict checks. Viewing status, testing a rule or replaying history leaves it asleep. An authorized connection, DNS lookup, backup attempt, manual tool request or configured download using that server can start it. Tailscale clients stay available for private names, routes and device discovery.

- Startup shares the request’s existing time limit. Simultaneous requests share one startup. Starting WireGuard can resolve the configured endpoint through Android and send WireGuard keepalives. A start in the session history records client setup. **Connected** requires a recent handshake.
- TCP waits for the upstream connection. Before an app datagram or UDP DNS request goes through an on-demand VPN, Luna waits for a recent handshake with the appropriate peer. If setup or the attempt fails, the existing route and DNS policies control any retry. A sleeping primary alone never authorizes a direct fallback.
- The idle timer counts from the last socket closing, including connections used for DNS and downloads. WireGuard’s own keepalives do not reset it. Choosing **Off**, removing a route or changing networks can still interrupt existing connections. A VPN status condition that requires a confirmed connection cannot itself wake a sleeping VPN.

### Automatic WireGuard choices

[Server selection](GUIDE.md#wireguard-server-selection) ranks only enabled WireGuard servers within the chosen provider or folder. It cannot enable another tunnel, bypass a protection or add a direct fallback. A second attempt within that group still uses the same route. DNS follows its own route and backup settings. It can share an assignment with app traffic when both use the same group and Luna can match the same app or destination.

Luna uses recent peer handshakes and five minutes of traffic measurements without sending probes. The measurements reflect the destinations and loads each server actually handled. After two consecutive TCP failures Luna favors alternatives. A canceled connection, a refusal by the destination or an address outside a tunnel’s allowed routes does not count toward those failures. For UDP an always-connected server needs a recent handshake with the appropriate peer to keep its assignment ahead of confirmed alternatives. An eligible on-demand server can wake to honor an existing assignment. Without an assignment, Luna prefers a healthy running server. If recent connections repeatedly failed, it can start another eligible VPN instead.

Assignments are temporary preferences. The index holds up to 4,096 entries in memory, dropping the oldest first. Stopping Luna, changing profiles, changing server preferences or switching underlying networks clears it. Concurrent requests can start before the first one succeeds. A name discovered later in Activity cannot change an earlier choice. When you save Activity, each affected record can include the reason and performance figures at the time of selection. Backups and configuration snapshots save the preferences only.

## Firewall rules

Luna Net checks matching rules in priority order. A block wins over a route, so a later rule can still block an address for an app that normally bypasses the VPN. A [stop setting](GUIDE.md#rules) can prevent Luna Net from reaching that later rule. When you change a policy, Luna Net rechecks open connections and closes those the new policy no longer allows.

**Destination countries** use an offline lookup of the public IP. The rule does not send the IP to a location service or request addresses for a domain. A missing record can match **Unknown country**. If a rule needs the database and Luna Net cannot read it, the connection is blocked. Country rules exclude DNS lookups and nonpublic addresses. A CDN or shared IP can serve multiple sites, and the database may place a server in a different country from its physical location.

**Destination network operator** checks public IPs against the offline ASN database. An unmapped address can match `?`. A rule that needs an unreadable database blocks affected traffic. A saved operator approval also needs a positive match. Missing data cannot silently lift a matching operator restriction. Operator and address conditions do not establish the identity of a website.

### Global protections

[Global protections](GUIDE.md#global-protections) belong to this installation and apply across profiles. A profile chooses the route. If a protection forbids the selected route, Luna blocks the request. It never treats a prohibition as permission to use a different route. Within a provider or folder, only allowed servers are eligible. A forbidden backup is excluded even during a failure. Any matching protection can veto the request. A stop, list exception or interactive approval cannot lift a protection.

- **App identity.** A missing app identity could belong to any protected app, so all matching destination restrictions apply. This can block unidentified system DNS requests. A different app acting as a proxy may have its own identity.
- **Destinations.** A website restriction requires [usable name evidence](#website-matching). A global website protection can require opening-message inspection even after a stop. IP selectors apply to connections. DNS questions use their names because Android normally sends them to a synthetic address.
- **DNS.** Luna checks the chosen DNS path separately, including custom servers and fallback. Local-only access requires a direct route to a private or link-local address. Private DNS protection permits private and link-local resolver addresses and local MagicDNS answers. A private address alone cannot establish who operates a server, where it forwards queries or whether the connection is encrypted. The contents of an app’s own encrypted DNS session are outside this check.
- **Changes.** Luna rechecks open flows and cancels pending approvals on protection changes. A configuration snapshot cannot roll protections back. Encrypted backup imports add selected protections alongside those on the device. A new Tailscale identity or a different WireGuard configuration cannot silently take the place of a required connection. Review missing requirements in Rules.

Protections take effect when Luna installs the policy. They cover traffic routed through Luna and the selected routes used by its network tools. They cannot protect traffic outside the Android VPN, control tunnel establishment or enforce a policy while Luna is off.

### Device and connection conditions

Under **Conditions → Device and connection**, a rule can check charging, minimum and maximum battery percentage (inclusive), screen state, device lock, metering, roaming or the status of a saved VPN. Screen state and lock are independent. Metering and roaming refer to the underlying network. These checks need no new Android permissions.

**Confirmed** requires an online phone and either a WireGuard handshake within the last three minutes or a running Tailscale client. **Off or unconfirmed** also matches an idle WireGuard tunnel with an older handshake. These readings use existing client status. They do not probe a destination, start the VPN or guarantee a working route. Keep a backup or blocking policy for connection failures.

If a rule otherwise matches but a required reading is unavailable, Luna blocks that traffic. For example, a missing Wi-Fi name on Wi-Fi cannot establish that the phone is outside the home group. A deleted VPN has no status and cannot count as off. Activity shows the missing reading. A History preview marks missing evidence as unknown. In **Tools → Test a rule → Test conditions**, you can supply sample readings without changing the phone or sending traffic.

Luna rechecks open connections when it detects relevant changes, including local schedule boundaries. A connection that no longer fits the allowed route can close and the app may need to retry. Detection follows Android updates and the service polling loop. A state change can take effect after the physical event.

### Trusted networks

Luna checks the [saved criteria](GUIDE.md#trusted-networks) against the current Android connection. Each check accepts any of its alternatives. All configured checks must pass. A different Wi-Fi name, access point, gateway or subnet establishes a mismatch even if another reading is missing. Mobile data and Ethernet count as outside. Without a definite mismatch, any missing required reading leaves the result unknown.

- **Unknown** satisfies neither *On this network* nor *Outside this network*. An otherwise matching rule blocks the request. An approval cannot grant access on that basis. A profile trigger won’t activate and a saved device skips the restricted local path. Choose a cautious fallback profile.
- **Groups** match any confirmed member. A plain Wi-Fi name in a group can match independently of a trusted network in that group. Outside requires a definite mismatch for every member.
- **History previews** reuse recorded results for the same checks. Renaming the network preserves the match. Changing a check can leave earlier events without usable evidence.

Wi-Fi names, access point IDs and IP settings can be copied or reused. They cannot authenticate a network or server. Verify the server’s identity in the app or pin sensitive traffic to an authenticated tunnel.

### Automatic actions

[Automations](GUIDE.md#automations) run locally while Luna Net is running. A manual profile selection pauses them. Each evaluation starts from saved settings and applies temporary changes before the engine checks global protections. Disabling a profile rule can allow traffic that the rule blocked. Turning off a connection can activate an existing backup, including an explicitly selected direct backup.

Missing app, power or network readings cannot satisfy the corresponding condition. **Unrecognized Wi-Fi** deliberately includes unverifiable Wi-Fi. Use a restrictive fallback for the period before a match or while an action waits to start. Android updates, app state access and Luna’s polling can delay changes. The automation decision log and timers live in memory for the current session. The saved criteria and actions are part of encrypted settings, snapshots and selected backups.

### Interactive approvals

The [interactive firewall](GUIDE.md#interactive-firewall) is off by default. It checks traffic handled by the phone’s VPN interface, including intercepted DNS and new TCP and UDP flows. Existing policy blocks, filter lists, private network restrictions and DNS protections still apply. An approval gives permission to try the route and backups the profile already allows. The displayed route is the first intended candidate. Availability can change before a successful connection.

- Luna holds unfamiliar requests locally while waiting. The firewall groups simultaneous retries for the same app identity, destination, protocol, port, network and route. DNS questions for the same name can share an answer. The queue accepts up to 32 distinct prompts and 128 waiting operations. Overflow blocks, even with **Allow once** on timeout. An app may time out first and need a retry.
- A one-time DNS approval can also authorize one connection to an address in the reply for up to 15 seconds. This requires the same app identity, a valid unambiguous association and a matching name. A conflicting second name prevents reuse. A DNS timeout that allows the lookup gives no follow-on permission. Scoped decisions use their own conditions.
- When the [opening name](#website-matching) and an unambiguous DNS name both apply, a saved block on either wins. Future connections require approval for both. DNS lookups have no destination IP to match. A lookup and the resulting connection may be attributed to different apps. A per-app restriction depends on Android identifying that app. Use the profile’s option to block unidentified apps when this matters. An approval for unknown apps can affect more than one app.
- Applying a more restrictive policy, changing networks or stopping Luna can cancel pending requests. Luna rechecks open connections and can close them. Adding only saved approvals leaves unrelated prompts intact. Changes to the watched apps, destination groups or relevant offline databases can end temporary decisions early. A temporary decision can also be revoked. Previews and **Test a rule** use saved policy and show where Luna would ask.
- Notifications show one waiting request and the queue count. They use an opaque request ID, expire with the request and keep quick actions limited to one answer. With app lock enabled, details and actions are available inside Luna. Blocking notifications leaves the timeout and the in-app queue active.

### Website matching

When a website rule, domain list or interactive approval can affect a new connection, Luna checks the opening message locally before contacting the destination. A TCP handshake with the app can therefore succeed even if Luna blocks the request. The app-side packets can appear in Activity with zero bytes forwarded. This check makes no extra DNS requests and works independently of the capture limit and saved history.

Luna first checks which rules can apply using the app, address, network, time, app state, port and protocol. An earlier rule that stops processing can make the name unnecessary. A route choice alone leaves later blocks in effect. A stop on a failed condition still needs the name if the website determines which traffic the stop covers. Domain lists require a name check unless a matching rule already skips them. When a stop depends on an unresolved country, Luna keeps any potentially necessary name check.

Luna uses the same rule order, conditions, exceptions, stops, lists and backups as for other destinations. A name affects which route carries the original address and port. It never replaces that address or creates a DNS association for another connection.

- **Name sources.** A readable HTTP/1 Host or TLS server name takes priority over an inferred name. With an outer TLS name or a QUIC server name, Luna also checks a different, unambiguous DNS name if available. Both names share one rule order. A rule must satisfy its website, category and company conditions on the same name. An allowlist for one name does not cancel a blocklist hit on the other. Ambiguous DNS hints are for display only.
- **Hidden or misleading names.** Encrypted ClientHello can expose only a shared public name. Apps can supply their own names, use a proxy or connect by IP. A name does not verify who owns the destination. For a strict boundary, restrict the app, address and allowed routes as well. When there is no usable name, Luna evaluates the remaining conditions and profile default.
- **One decision per connection.** Luna checks the first request. A later request, a second site using the same HTTP/2 or HTTP/3 connection, or a new exchange on an existing UDP flow can use that route without another name check. Changing rules rechecks open connections. When a website policy newly covers an uninspected connection, Luna closes it so the app can reconnect.
- **Inspection limits.** Luna reads up to 64 KiB of the initial TLS handshake or 32 KiB of HTTP/1 headers with an 8 KiB request line. For QUIC v1 and v2 it checks up to 16 initial datagrams within 64 KiB. Unsupported, malformed or oversized messages can leave the name unknown. Later protocol upgrades, including STARTTLS, cannot change the opening route.
- **Timing.** These waits apply only when a name check is needed. Luna proceeds as soon as it has a complete opening message or can tell the protocol carries no usable name. On TCP ports 80, 443, 8080 and 8443 a socket that sends nothing for five seconds closes locally. On other TCP ports, after 250 ms of silence Luna uses the information it has so a server can send a greeting. A delayed name can miss that decision. An incomplete web request or QUIC handshake that times out during the two-second read window fails locally. A change of profile or network cancels pending inspection.
- **Connections opened in advance.** On web ports, when a name could change the decision, Luna waits for the app to send data before opening an outbound connection. The port, a previous visit or a DNS hint alone cannot confirm what the app will request. In **Activity → Connection → Timing and data**, the website check includes time spent waiting for the app. The connection timeline measures each step from the same start.

## DNS protection

**Use the requesting app’s connection** means Luna Net evaluates the lookup for the app Android identifies. For example, a browser routed through a WireGuard server can use the DNS servers in that server’s configuration. A separate DNS rule can change that choice. Android sometimes identifies the system resolver as the sender.

Luna Net handles ordinary TCP and UDP DNS on port 53. Reading the question and reply adds no requests. A valid DNS error goes back to the app. If a resolver can’t be reached, Luna Net can try other configured servers, then the profile’s **If the DNS servers fail** route. This backup is independent of the traffic backup and uses its own DNS servers. A custom DNS-over-TLS setting or provider filter may therefore apply only to the primary route.

Turn off **Use profile DNS backup** in a DNS rule to stop after the selected servers fail. Blocked lookups, local answers and MagicDNS queries skip public DNS backups. If a Tailscale route changes during a lookup, Luna Net rechecks before sending the question, trying a backup or accepting the answer. It discards stale replies. A question already sent can’t be recalled.

An enabled, unexpired [local answer](GUIDE.md#local-dns-answers) reserves its names across the active profile. Only a rule targeting the name can send it to a resolver. A missing app match, a failed condition or an earlier stop that leaves no eligible DNS choice blocks the lookup. A matching block still wins. Changing profiles, disabling the rule or letting it expire can release that protection.

Local answers return A and AAAA records with a 30-second lifetime. Other record types and missing address families return an empty answer locally. Apps may cache addresses across network changes or skip DNS entirely. A local answer grants no connection permission. The resulting traffic still needs an allowed route, and a shared IP alone cannot distinguish two private networks.

Android Private DNS and apps with their own encrypted DNS can hide names. IP, port and app rules can still apply. **≈** marks a name inferred from DNS. If several names share an address, a conflicting match can appear in Activity but cannot select a route. See [how names are matched](CAPTURE_COMPARISON.md#which-name-did-the-app-use).

## Private devices and Tailscale

With **Network → Automatic Tailscale routing** on, automatic routing requires a unique, current match. Each Tailscale account has its own identity and device list. A route must also be usable inside that account’s Tailscale network.

| Situation | Automatic routing |
| --- | --- |
| A selected account is still loading its first device list | Luna Net blocks automatic Tailscale choices, local addresses and short names like `nas`. Unrelated public traffic can continue. |
| No account recognizes a Tailscale address or a name ending in `.ts.net` | Luna Net blocks the request instead of using your public route. |
| Two accounts claim the same name, IP or subnet | Luna Net blocks the ambiguous destination. Create an exception on the intended device to select its network for the device addresses and exact MagicDNS names. |
| A route changes while a connection opens | Luna Net checks the automatic choice again before trying a backup and before handing the connection to the app. It closes a connection whose route is no longer valid. |
| A device disappears, a subnet is withdrawn or an account is switched off | Remembered destinations stay blocked across restarts, even if a different account now claims them. A stored record alone can never authorize a connection. |
| An app asks for the name behind a protected IP | Luna Net checks the address against the same boundaries. It can answer from the matching device list or fail locally. |

Luna Net stores learned addresses, subnets, MagicDNS names and suffixes with each encrypted account, even when **Save new activity** is off. If Luna Net can’t save a new list, it keeps the destinations protected in memory and marks that network unavailable. If it can’t read a saved list at startup, it keeps the blocking policy in place.

To release an obsolete entry, connect that network and choose **Network → Automatic Tailscale routing → Review old destinations → Forget**. Other matching entries still apply. Removing an account deletes its list. Backups exclude these lists and Tailscale sign-ins.

**Your explicit route rules take priority.** A direct rule for `local` can send a home server’s address to a different device on hotel Wi-Fi. Restrict the rule to your home Wi-Fi or choose a named tailnet. A Tailscale backup still allows a direct attempt. [Direct-first routing](GUIDE.md#private-devices-and-failover) explains when Luna Net skips it. For sensitive destinations Luna Net has never learned, set a named route or block rule in advance.

### Saved device addresses

A [saved device](GUIDE.md#saved-devices-and-services) binds one virtual IP to an ordered list of private IPs, each on a specific network. While Luna handles traffic, it answers allowed standard DNS questions for a saved hostname locally. A reverse lookup of the virtual IP also stays local. A local DNS answer alone does not establish reachability. Private DNS and encrypted DNS inside apps can bypass these names. Removing a hostname releases the name for normal DNS resolution.

- Apps and packet captures see the virtual IP. Luna opens TCP and UDP sockets to the real address on the selected route. IP rules can match either address. Use the virtual IP to distinguish identical real addresses. Port 53 on the virtual IP is blocked.
- Explicit blocks, global protections and the profile’s access policy still apply. Automatic Tailscale routing can allow a saved Tailscale destination in private-only mode. An explicit rule can pin the virtual IP to a saved path or select a saved backup. A block on the virtual IP applies across paths. A block on a real IP prevents using that endpoint. The ordinary internet route and its backups cannot substitute for a missing path.
- Luna evaluates each path separately and tries eligible paths in order. If a local TCP connection has a backup, it gets up to two seconds to open. A failed socket open can advance to another saved path. Interactive permissions are checked again for that endpoint. An open stream stays on its chosen path. Luna never retries a failed sign-in, moves a live SMB session or resends unanswered UDP packets.
- A Tailscale target needs a current peer address or advertised subnet on that account. An exit node alone is insufficient. WireGuard needs an allowed route to the real IP. A local target needs a current LAN route and permission to go outside the VPN.
- A local path alongside a VPN path defaults to **Selected Wi-Fi networks**. The current name must match one of the saved names exactly. If Android hides it, Luna skips that path. [Background access](GUIDE.md#android-permissions) lets Luna read names while another app is open. Luna never substitutes a previously observed name.
- **Trusted network** requires all [configured checks](#trusted-networks) to pass. **Any Wi-Fi** explicitly allows all Wi-Fi names, including hidden names. A hotel or guest network can reuse your home server’s IP and receive a connection.
- All Wi-Fi options recheck the active Android network, the local route and any required checks before binding the socket to that network. A default internet route alone is insufficient. Connecting to the real IP directly follows ordinary rules, outside the saved path list.
- Luna checks virtual addresses against known LAN routes, selected WireGuard addresses and routes, and current Tailscale routes. Conflicts block the virtual address. When a path disappears, Luna closes affected flows on recheck. New connections can use another permitted path. Default internet routes and split defaults do not reserve the entire virtual address pool.
- Removing a device, changing its virtual IP or replacing every endpoint reserves the old virtual IP across profiles. This prevents cached answers from reaching a different server. The reservation stores only the address. These protections apply to traffic handled by Luna. When Luna is off, Android and the current network determine where apps can connect.

## Luna Net’s own traffic

Luna Net excludes its own package from the Android VPN so the tunnels can connect. WireGuard endpoint hostnames use system DNS. Tailscale needs network access for sign-in, coordination, peer connections and relays. Your network can see this connection traffic even when direct app access is blocked.

[Manual checks and list downloads](GUIDE.md#tools-and-external-requests) use their selected route outside ordinary per-app rules. The direct access restriction and global protections covering Luna Net still apply. DNS and WHOIS tools check known private destinations even when automatic Tailscale routing is off. Activity captures and exports have [separate privacy and storage controls](GUIDE.md#privacy-and-storage).

[Offline database downloads](GUIDE.md#offline-databases) only start on request. Both DNS and the HTTPS transfer use the selected connection. A stale or lost route stops the transfer. The app does not retry over direct internet. DB-IP or GitHub can see the request for a database and the selected route's public IP. Lookups against installed files happen locally and send no browsing history to a publisher.

## Configuration history

[Snapshots](GUIDE.md#configuration-history) use the device’s encrypted settings vault. They can retain WireGuard keys, VPN endpoints, private names and filter subscriptions after you remove the live entries. Use **Settings → Configuration history → Manage storage** to delete copies. Traffic cleanup and settings exports leave this collection alone.

A restore requires a local undo copy and the same settings version you reviewed. If Luna cannot save that copy it cancels the restore. A failed optional automatic snapshot reports an error and allows the ordinary edit to proceed, so a new block can still take effect. A live restore uses the same policy update path as editing the configuration. Check actual routes and DNS after a change. Traffic preview uses recorded inputs and does not verify connectivity.

A missing VPN does not grant direct access. Selective restores check dependencies in the target profile. A whole setup can include an unavailable route, which retains its configured backup or blocking behavior. A backup explicitly set to regular internet can still bypass a VPN. Tailscale account keys and prior private route claims are outside the snapshot. An existing account keeps its local identity. A removed account needs a new sign-in. Changing a subscription’s source or route can leave automatic downloads disabled until you authorize them again.

## Check your setup

Start with **Tools → [Protection audit](GUIDE.md#protection-audit)**. It inventories the selected profile, including DNS, exceptions and backups, and reads Android’s VPN status while Luna runs. It sends no test traffic. Review each profile that can activate automatically.

Use **Rules → Review** to find stops that can skip a later rule and rules that explicitly allow direct access. Before saving an edit, [preview it against History](GUIDE.md#preview-a-rule-change) and inspect **New traffic outside the VPN** and **Unknown**. Preview checks recorded events locally. It cannot establish what reached a server or what an unobserved app might send.

1. In **Tools → Test a rule**, select an app and destination. Test **Connection** and **DNS lookup** separately. [Simulate failures](GUIDE.md#simulate-failures) together and check the expected result. The test holds the profile fixed, models route eligibility and sends no traffic. It cannot predict a handshake or replace a live network transition test.
2. Open the site or service. Find its record in **Activity**. Check the route, tap **Rule** or **Rules** for matches and expand **Routing and firewall** for attempts. Check the DNS event separately.
3. Optionally run [Check public IP](GUIDE.md#check-public-ip) through one chosen route. The HTTPS check uses TLS certificate verification. UDP binding replies and DNS observations can be affected by network intermediaries. The DNS result identifies the last resolver visible to the diagnostic service. A shared or unexpected IP is a reason to investigate. A match cannot establish that all apps, protocols or network transitions are protected.
4. For independent verification of the phone’s VPN behavior, compare what a destination and resolver received from a separate app with traffic observed on a network you control. Activity can only show traffic that reached Luna Net.

Saved activity loads locally in the background. After reserving the existing storage IDs and reading capture settings, the VPN can apply the profile and record new events while older entries load. The temporary startup policy still blocks forwarding until the profile is applied. Daily totals use an index of row numbers. App, date, route and usage values remain inside encrypted records.

[Packet inspection and payload searches](CAPTURE_COMPARISON.md#follow-a-tcp-stream) use available bytes on the device. They do not start network requests, install certificates or decrypt application traffic. Opening these views does not change the route or firewall decision.

[Capture files](GUIDE.md#capture-files) reads only the documents you choose. A cloud document provider may fetch a file. Luna analyzes it locally, without replaying packets, resolving names online or sending data into History, alerts, bookmarks or usage totals. Each open file has a separate in-memory index and a temporary encrypted packet store with its own random key. Luna removes the temporary filename before writing any packets. Closing the workspace or ending the process releases the working files. Protect the original documents separately.

[Linked activity](GUIDE.md#linked-activity) compares records locally. It never probes destinations or changes routing based on an inferred link. Saving a [bookmark](GUIDE.md#bookmarks-and-investigations) explicitly copies the selected event and its available captures into a separate encrypted database. This works while saving is paused. It does not preserve the session key or turn on recording for other activity. Remove these copies from **Activity → Bookmarks**. History cleanup and deletion leave them intact. A bookmark export gives the chosen document provider unencrypted data, including any shared bookmark notes and tags.

While a record is open, Luna reuses reads of captured bytes and protocol details across its sections. After app lock, the viewer checks the capture again before displaying bytes. Search terms and inspected packets stay out of Android’s saved instance state. Using **Copy** in the byte viewer puts ordinary text on the system clipboard, where Android can preview it.

[Direct traffic and DNS routes](GUIDE.md#direct-traffic-and-dns-routes) use the recorded decision and upstream attempts. A selected resolver or an open UDP socket alone cannot confirm delivery. A direct attempt may expose a destination even if the request ultimately succeeded through a VPN. Check **Attempts only** as well as the direct totals. DNS embedded in an app’s encrypted traffic may be visible only as a connection. Luna’s own tunnel and control traffic stays outside these reports.

The [timeline](GUIDE.md#connection-timeline) reconstructs changes from retained events. It can show when Luna blocked requests during startup or recovery and when traffic was next forwarded. It cannot establish uninterrupted protection, an exact outage duration or what happened while the service was stopped. VPN state changes need recorded readings from rules that use those conditions. Rule changes use a per-session revision number without copying rules into events. Pausing, deleting and expiring history apply to these reports too.

See [automated test coverage](CONTRIBUTING.md#native-engine), the [Android update check](DEVICE_TESTS.md#android-17-update-check) and the [independent Wi-Fi test](DEVICE_TESTS.md#independent-wi-fi-check).
