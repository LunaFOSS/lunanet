# Luna Net user guide

[Install Luna Net](README.md#get-started) · [Start on Home](#start-on-home) · [Leak protection](#leak-protection) · [Android limits](#android-limits)

Tap the magnifier on **Home** or in **Settings** to browse by tab or search for a feature. Try `exit node`, `kill switch` or `capture storage`. Features open in their own tabs. For a setting, Luna highlights the control and Back returns to your search.

| I want to… | Where to start |
| --- | --- |
| Switch servers, add a tailnet or use an exit node | [Network](#network) · [WireGuard chains](#wireguard-chains) · [Tailscale exit nodes](#tailscale-exit-nodes) · [Profiles](#profiles) |
| Change settings when I move networks or open an app | [Trusted networks](#trusted-networks) · [Automations](#automations) |
| Route traffic or restrict access | [Rules](#rules) · [Interactive firewall](#interactive-firewall) · [Groups and schedules](#groups-and-schedules) · [Preview a change](#preview-a-rule-change) |
| Limit transfer speeds or favor an app when the connection is busy | [Bandwidth and priority](#bandwidth-and-priority) |
| Limit data use or change routes after a threshold | [Data budgets](#data-budgets) · [App traffic rules](#app-traffic-rules) |
| Control website lookups and filtering | [DNS and filters](#dns-and-filters) · [DNS answer protection](#dns-answer-protection) · [Website rules](#website-rules) · [Domain categories](#domain-categories-and-companies) |
| Investigate traffic or get notified | [Activity](#activity) · [Bookmarks and investigations](#bookmarks-and-investigations) · [Network reports](#network-reports) · [Saved views and alerts](#saved-views-and-alerts) |
| Identify a destination | [IP locations](#ip-locations) · [Domain reports](#domain-reports) · [Offline databases](#offline-databases) · [Tools](#tools-and-external-requests) |
| Manage records, backups or app access | [Configuration history](#configuration-history) · [Saving and clearing](#saving-and-clearing) · [Privacy and storage](#privacy-and-storage) · [Permissions](#android-permissions) · [Appearance](#appearance-and-app-information) |

## Start on Home

Choose a mode on **Home**. The choices open automatically on first setup. Tap **Mode** to change it later. The status panel shows the next step, such as **Import VPN file** or **Connect VPN**. Tap the same panel to stop. Android asks for VPN permission even in firewall mode because Luna Net uses one Android VPN interface to filter and forward traffic for all modes.

| Mode | Default internet access | Private access |
| --- | --- | --- |
| Firewall only | Regular Wi-Fi or mobile data | Your local network |
| VPN | Selected WireGuard server | Networks reachable through that server |
| Tailscale | Choose regular internet or block other traffic | Selected Tailscale networks |
| VPN + Tailscale | Selected WireGuard server | Tailscale devices and approved subnets |
| Custom | Your routes, DNS and backups | Your selected connections and rules |

**Home → Edit defaults** opens the same controls as **Network → Default connection**. Mode changes take effect when you confirm them. Standard modes use DNS from the selected route and clear default backups. **Custom** keeps your saved routing combination. Your rules, direct access restrictions and activity settings apply across modes.

- **WireGuard** — Choose **VPN → Import VPN file**. Select one or more configurations or a ZIP of `.conf` files. A single full-tunnel configuration with usable DNS can become the first default automatically. For a batch, pick a server. Provider features such as Proton NetShield must be included when you obtain the configuration.
- **Tailscale** — Add a network and sign in through the browser. If your rules prevent the browser from reaching the sign-in page, stop Luna Net and sign in from the network’s details. To send internet traffic through your own server or Mullvad, [choose an exit node](#tailscale-exit-nodes).
- **Local network** — On Android 17 and later, grant **Nearby devices** when prompted to reach local services or a router’s DNS server directly. If access is off, use **Allow local network access** on Home.
- **Quick Settings** — On Android 13 and later, tap **Add** beside **Quick Settings tile** in Luna Net’s Settings. You can also add or remove the tile in Android’s Quick Settings editor. Luna hides the setup row while the tile is installed. Tap the tile to start or stop Luna Net. Hold it to open Home without changing the connection. Unlocking and changes that need review open the app.
- **Live notification** — See download and upload speeds for all traffic handled by Luna Net. Expand for session totals. Swiping the notification away leaves Luna Net running and it returns on the next update, even while idle. Use **Stop Luna Net** to disconnect. App lock, Always-on VPN and Android lockdown hide this action.

## Leak protection

**Android controls whether apps can bypass Luna Net. Luna Net controls where their traffic goes next.** For example, a rule that sends an app over regular internet still works with Android’s VPN kill switch on.

If you want apps to stay offline whenever their VPN is unavailable, start in **VPN** or **VPN + Tailscale** mode.

1. Open **Settings → Stay protected → Open Android VPN settings**. For Luna Net, turn on **Always-on VPN** and **Block connections without VPN**. Return to **Stay protected** to check both switches while Luna Net is running.
2. In **Network → If it fails**, choose **Block until available**. In **Network → DNS**, choose **Use the requesting app’s connection**. Expand **DNS servers and backup** and set **If the DNS servers fail** to **Block until available**.
3. If you want to prevent *all* direct routes in this profile, turn on **Network → Extra protection → Block traffic outside the VPN**. This also blocks direct access to your home network. Repeat for any other profiles you use.

Read [How Luna Net protects your traffic](PROTECTIONS.md) for startup, tunnel failures, DNS and private networks, or jump to [Check your setup](PROTECTIONS.md#check-your-setup).

### Protection audit

Open **Tools → Protection audit** or **Settings → Stay protected → Protection audit**. The first panel summarizes which traffic the selected profile allows outside the VPN and what Android reports about its VPN switches. Start Luna Net to check the switches.

- Tap a default, backup or DNS choice to review or change it. Check automatic list updates too. Each subscription has its own route.
- Open **Rules that skip the VPN**, **DNS overrides** or **Rules with backups** to find exceptions in priority order. A rule can appear in several groups. The audit includes enabled rules that have yet to expire. Conditions, earlier rules and **Block traffic outside the VPN** can prevent a choice from taking effect.
- To check a particular app and destination, use **Tools → Test a rule**. To see what happened, open a [recorded activity report](#direct-traffic-and-dns-routes) at the bottom of the audit. These reports include retained events across profiles.

## Network

**Default connection** handles traffic left over after routing rules. **If it fails** chooses a backup. Without an available backup the affected traffic is blocked. **Extra protection** can block all direct access, including local routes and direct backups, or block traffic whose app Android cannot identify.

To find a server, combine words from its name, provider, location or folder. Searches and filters show matches inside closed folders. Clear them to restore your folder layout.

The switch beside each VPN or Tailscale network makes it available to the current profile. Enabled clients start with Luna Net unless you choose [On demand](#when-to-connect-a-vpn). Provider account and device limits still apply.

To use Proton VPN for most traffic and Mullvad for Firefox, set Proton as the default, turn on Mullvad, then choose **⋮ → Route apps through** on the Mullvad card. Select Firefox and save.

- **Switch VPN** on Home or Network changes the default WireGuard server. Favorites and recent choices appear first. With more than six alternatives you can also filter by **Selected**, **Favorites** or **Recent** when available. The previous server stays on if a saved device, rule, DNS setting, download or backup needs it, or if you choose to keep it. Explicit DNS assignments stay in place.
- **Add → New folder** creates a folder. Use **⋮ → Move to folder** on one entry or **Folders → Move connections** for a batch. Renaming a folder updates its routes. Choosing a whole provider or group as a destination uses only its selected WireGuard servers. Tailscale networks in a folder can be chosen individually.
- **Remove VPN** or **Remove Tailscale network** disconnects the selected client, removes it from every profile and removes its current keys. WireGuard keys can remain in [snapshots](#configuration-history) and exported backups. Rules retain their targets so backups and blocking still apply. Remove any unwanted device registration separately in Tailscale.

### WireGuard chains

A chain is a separate VPN in your library. If you have Florida and Georgia, you can keep both servers and save **Florida → Georgia** and **Georgia → Florida** as two more choices.

1. Open **Network → WireGuard chains → Add chain**. Choose Florida as the entry and Georgia as the exit. Sites see the exit.
2. Optionally enter a name or choose a folder. Under **Provider**, you can include the enabled chain in automatic selection by provider. Leave the name blank to use the hop names. Tap a hop to replace it, use the arrows to move it or choose **Add hop** to extend the path.
3. Choose **Save chain**. A new chain starts off in every profile. Saving it leaves your current server connected.
4. Choose the chain in **Switch VPN**, or enable it in **Network** and select it for a rule, DNS, a backup or a saved device. You can set a chain to [connect on demand](#when-to-connect-a-vpn). To save the opposite direction, add another chain and choose the servers in reverse order.

The switches on the individual VPNs control standalone access. The chain starts its own hops as needed. You can use Florida alone alongside Florida → Georgia because both start with Florida. Using Georgia alone alongside that chain would reach Georgia through two paths. With the same client and server keys, you’ll need to switch between those routes or import separate client configurations. See [WireGuard limits](PROTECTIONS.md#wireguard-chains).

Tap the chain to see each handshake. In **Activity**, open a connection or lookup and expand **Routing and firewall** to see the path it used. **Test a rule → Simulate failures** lets you take a hop offline in a simulation.

**Reverse order** changes the chain you’re editing. Saving a different path affects every profile that uses that chain and can interrupt its open connections. **Remove chain** keeps the individual VPNs. Remove a server from all chains before deleting it.

### When to connect a VPN

Open **Network → ⋮** on a WireGuard server and choose **When to connect**. You can also tap the server name.

| Choice | What happens while Luna Net is running |
| --- | --- |
| **Always connected** | Start with Luna Net and stay connected. This is the default for enabled servers. |
| **On demand** | Wait for traffic that needs this server. Disconnect after 5 idle minutes, or pick a preset or custom time from 1 to 1,440 minutes. |
| **Off** | Leave the server unavailable. The switch on its card turns it back on with its saved startup preference. |

For example, keep your usual server as the fixed default and set a second VPN to **On demand** for a browser rule. The browser’s first DNS lookup can start the second VPN if its DNS follows the rule. Open streams, including paused transfers, keep it running. The timer begins after the last connection or lookup ends. A new request resets it.

When a rule, backup, DNS setting or saved device points to a VPN that’s off, you can choose how to enable it in that editor. The choice applies to the whole profile. A server selected by name as the default stays connected whenever enabled. If you later switch defaults and keep the old VPN enabled, its saved timer resumes. An automation that explicitly connects a VPN keeps it on while that action applies.

**Waiting for traffic** means the VPN is available to start. Open the server to see who’s using it, when it will disconnect if it stays idle, and **Recent starts and stops**. The last 12 changes stay in memory until the client is removed or restarted. For an individual connection or lookup, **Routing and firewall** shows which VPN it asked to start. See [what can start a VPN](PROTECTIONS.md#on-demand-wireguard).

### WireGuard server selection

**Keep one default server.** Choose a server by name on Home or use **Network → Use as default** on its card. Open **Network → Server selection** to check for **Fixed server**. Turning on more servers doesn’t split traffic between them. Rules can send specific traffic elsewhere without changing the default. Leave **If it fails** set to **Block until available** to stop affected traffic while the server is down. A backup or an automation can change the path if you set one up.

**Let Luna choose automatically.** Turn on two or more WireGuard servers in one provider or folder. Choose where to use them.

- **For one app**, create an app rule and choose **Any VPN in** a folder for its route. You can keep your default server fixed. Apps can share a folder and still use different selection settings.
- **For the default**, open **Network → Server selection → Automatic** and select a provider or folder. Review and save under **Internet access**. To switch back, select **Fixed server** and choose a name.
- **For other rules, backups or DNS**, use **Choose by provider** or **Any VPN in** a folder in the route picker.

Under **Network → Server selection → Automatic selection**, open **Profile settings**. For an exception, open **Providers and folders**, pick one and turn off **Use profile settings**. Turn **Use profile settings** back on to remove the exception.

**For one rule**, open **Server selection** in the rule editor and turn off **Use provider and folder settings**. Choose how to balance, reuse or rotate servers. Tap **Done**, then save the rule. For example, a browser can rotate every 30 minutes while a video player keeps one server per destination in the same folder.

Luna uses the rule’s settings first, then the provider or folder settings, then the profile settings. Each customized rule keeps its own turns and timers for each group. The override applies when the rule chooses a group for its connection, backup or DNS. A fixed VPN stays fixed. DNS has a separate backup policy.

**Choose servers by** decides which eligible server gets a new connection when Luna needs to make a choice.

| Choice | How it works |
| --- | --- |
| Balanced | Weighs connection time, consistency, successful connections and transfer speeds. |
| Fast connections, High transfer speeds or Reliable connections | Favors the selected performance measure. |
| Least busy | Prefers the fewest open and pending connections. |
| Lowest traffic | Prefers the lowest combined upload and download rate over five seconds. |
| Round robin | Gives each available server a turn. |
| Weighted | Set **Server weights** from 1 to 100. Weights of 3 and 1 give the first server about three of every four new choices when both are equally available. |
| Random | Picks from the available servers at random. |

Luna normally favors healthy running servers. With a balancing option, turn on **Include waiting VPNs** to give [on-demand servers](#when-to-connect-a-vpn) a turn too. Only a server Luna tries needs to start.

**Reuse and rotation** controls when Luna makes another choice. Pick a duration from one minute to one day or enter a custom number of minutes. Tap **Save changes**.

- **Per connection** makes a new choice each time.
- **Per app**, **Per destination** or **Per app and destination** keeps a choice for up to the selected time. Luna can choose the same server again. For a destination it uses the hostname known at routing time or the IP if the name is unavailable.
- **Rotate per app → At intervals** starts a timer for each app with its first successful connection, UDP reply or successful DNS lookup through the group. After the interval, the app’s next request tries a different server.
- **Rotate per app → Between sessions** waits for the app’s last connection through the group to close, then counts quiet minutes. A successful lookup through the group can restart that timer. Switching apps alone doesn’t end a session.

For example, choose **Round robin** and **At intervals** with 30 minutes for a browser folder. A download already in progress stays on its server. The first new connection after 30 minutes uses another suitable server if available. Rotation can wake a waiting VPN. If there’s no suitable alternative, Luna keeps the working server and checks again on the next request. Apps Luna can’t identify and shared Android DNS lookups skip per-app reuse and rotation. See [selection limits](PROTECTIONS.md#automatic-wireguard-choices).

**Check the results.** In **Network → Server selection → VPN traffic and performance**, use **Show traffic for** and **Compare** to see traffic shares, connections opened, open or pending connections, current speed or recent performance. Totals include fixed routes, DNS and tools on each VPN. They survive idle shutdown and reset when the VPN is turned off or rebuilt. A few large downloads can account for most bytes even when each server gets equal turns.

**Performance · Last 5 minutes** and **Recent performance** on a server use real traffic. TCP setup time includes the destination’s response time. Transfer speeds average busy seconds with at least 32 KiB transferred and need two such seconds per direction. Current speed includes idle time.

To see why Luna picked a server, open **Activity → the connection or lookup → Routing and firewall → Server selection**. **Tools → Test a rule** previews a choice without taking a turn. Random choices and live conditions can change the actual result.

### Trusted networks

Save a network once to use it across profiles, rules, firewall decisions and local device paths. If you have an **Unrecognized Wi-Fi** automation, changes to this list affect when it runs.

1. Enable [Wi-Fi name access](#android-permissions). Open **Settings → Trusted networks** or **Tools → Current network → Trusted networks**. Choose **Save current network** or **Add manually**.
2. Give it a label such as *Home*. Enter at least one exact, case-sensitive **Wi-Fi name**. Review the optional **Access point ID (BSSID)**, **Gateway** and **Local subnet** checks. Saving the current network can fill these in for you.
3. Use **Add another** for alternatives. For example, if you roam between two access points, add both IDs. One value in **each** section you use must match. For networks with different combinations of names and gateways, save separate entries to keep the pairs together.
4. Tap **Save network**. Open the entry to see which checks match and where you use it. Editing the checks affects all listed uses.

These details can be copied. [Check the limits](PROTECTIONS.md#trusted-networks) before granting access to a sensitive service.

### Saved devices and services

Use **Network → Saved devices → Add device** to give a private server its own address on this phone. For a Tailscale peer you can also open its entry under **Devices** and tap **Save device**. On a device with multiple paths, tap **Edit paths** to change their order or availability.

1. Name the device. For **Connect through**, select a Tailscale network, a WireGuard tunnel or **Local network**. Enter its real private IP on that network. Saving a peer fills in its Tailscale address.
2. Optionally enter a hostname such as `files.home`. Luna chooses a free **Virtual IP** of the same IP version. Expand it to choose your own.
3. Save the device. While Luna is running, use its hostname or virtual IP in your app. Tap the copy button beside either value. Use the IP if the app handles its own DNS. For HTTPS, use a hostname covered by the server’s certificate.
4. Under **Add service**, give a TCP or UDP port a name. Open the service to copy its address or create a rule for its virtual IP, protocol and port. Port 53 is reserved for DNS. Naming a service leaves access to other ports unchanged.

You can also [find an advertised service](#local-services) and save it from Tools. For a supported computer, open **Wake device** to configure [Wake-on-LAN](#wake-on-lan). Replacing all device endpoints clears its wake settings. Changing the path order keeps them.

**One file server at home and away.** Open its Tailscale peer and tap **Save device**, or edit an existing saved device. Select **Prefer home Wi-Fi** and enter the server’s local IP. Under **Use local IP on**, choose which networks can reach the server outside the VPN.

- **Trusted network** requires a [saved network](#trusted-networks) to match. For example, save *Home* with both a Wi-Fi name and an access point ID to require both before trying the local address.
- **Selected Wi-Fi networks** is the default with a backup. Choose **Use current Wi-Fi** or type an exact name. **Add Wi-Fi name** lets several networks share the same local IP. Follow [Wi-Fi name access](#android-permissions) to keep names available while using other apps. Luna skips this path if the name is hidden or doesn’t match.
- **Any Wi-Fi** lets Luna try the address on any Wi-Fi with a local route to it, even with Wi-Fi name access off. **Another network may have a different server at the same IP.** Apps could send it data or sign-in details. For file shares, prefer selected networks.
- **Any local network** is available for devices with only a local path. It also allows other connections with a matching local route, such as Ethernet.

Save the device and use its virtual IP or saved hostname, such as `files.home`, in a single SMB profile. Keep the Tailscale network enabled for remote access. Luna tries the Tailscale address when the local path is unavailable or the local TCP connection fails to open. After changing settings, start a new connection to test the preference. An existing transfer keeps its original path while that path is allowed.

- **Add access path** lets you combine up to eight networks. Use the arrows to set their order. Use IPv4 on every path or IPv6 on every path.
- All profiles share saved devices. Each profile controls which networks are on and which requests it allows. **Follow saved device paths** respects that order. To keep an app on one path, create a rule for the device and app, select that network and leave its backup set to block. To block a service on every path, use its virtual IP, protocol and port. Test your choices under **Tools → Test a rule**.
- Adding or reordering paths keeps the virtual IP. Replacing every endpoint requires a fresh virtual IP. Luna blocks the old address after replacement or removal. Update apps and rules that used that address. See [routing limits](PROTECTIONS.md#saved-device-addresses).

Two different servers can also share a private IP such as `192.168.1.42`. Save them as separate devices on their respective networks and assign distinct virtual addresses. A connection to the original IP or a peer’s usual MagicDNS name still follows ordinary routing rules.

Open the saved device or its Tailscale peer to see **Active now**. Tap a path and open a connection to see why Luna chose that route when it started. **Access paths** shows current availability, which can change during a transfer. The peer’s Tailscale link can be idle while the local path carries traffic. For retained activity, open the saved device and check **Traffic by path**, **Traffic by service**, **Observed responses** or **Device report**. In **Activity**, use **Device path** to filter or group the records. These reports use observed traffic without sending availability probes.

While Luna Net is running, expand **New connection** on the saved device. Compare the first path Luna would try with **Active now**. A transfer opened on Tailscale can stay there even after local access becomes available. Check the reason beside each skipped path and open **Test another connection** to change the app, service or network. This preview sends no requests to the server.

The example uses the app, protocol, port and recorded app state of the open virtual connection with the most traffic. With no such connection, Luna uses your first saved service or TCP port 443 with the app unidentified. You can also open a saved service and choose **Preview rules**. A real connection can fail or use a backup even when the first path meets all checks.

For a live check, open a saved TCP service and choose **[Test connection](#test-connection)**. Pick one access path. For example, test a file server over the local network, go back and repeat with Tailscale selected. Each check stays on the selected path even if the other one is available.

For a Tailscale peer, **Direct over Tailscale** means the two peers are communicating through Tailscale without a relay. Luna shows the relay when available. **Last TCP connect** measures how long a recent successful connection to the peer’s own address took to open. It expires after two minutes or a network change. Connections through a subnet router or exit node do not measure the peer itself.

### Tailscale exit nodes

1. In **Network**, connect your saved Tailscale network and tap its name. **Devices** lists your tailnet machines and their shared subnets. With more than six devices, search by name, IP, subnet or a saved device’s label, hostname or virtual IP. A machine you run as an exit also appears under **Exit node**.
2. Open **Exit node**. Your own exits appear first, followed by available Mullvad locations grouped by country. Expand a country or search by city, country, hostname or IP address. Mullvad servers appear when Tailscale grants this Luna Net device access to the add-on.
3. Pick an exit and tap **Save changes**. Every profile and rule using this saved network shares one exit. Choosing an exit leaves your current default and DNS settings in place.
4. To use it for unmatched internet traffic, tap **Use as default** on the network card. For selected apps, use **⋮ → Route apps through**. The [private device setting](#private-devices-and-failover) handles private routes independently.
5. To send public DNS through the exit, choose the network under **Network → DNS** and enter a resolver IP under **DNS servers and backup**. For a single app, use the rule’s **More options → Custom DNS server**. MagicDNS alone covers tailnet device names.

Choose **None** and save to clear an exit. A missing exit stays selected until you change it. Check **If it fails** for the backup or block policy.

### Profiles

Tap **Profiles** or the current profile name on Home, Network, Rules or Tools to switch. On a narrow screen, tap the **Switch profile** icon. **New profile** copies the current configuration without its triggers. Turn off **Copy** for a blank profile that blocks unmatched traffic. To prepare a profile without switching, use **Settings → Profiles and automation → New profile**. Profiles share the VPN library and sign-ins. Each has its own enabled clients, defaults, rules, DNS and lists.

Under **Manage profiles**, combine network type, Wi-Fi name, time and foreground app. The first matching profile wins. The selected profile is the fallback. Picking a profile manually pauses automation until you choose **Resume automatic switching**.

For a home profile, edit it and open **When to switch automatically → Trusted network**. Choose *Home*, save and enable **Switch automatically**. Choose a profile suitable for unfamiliar networks under **When nothing matches**. If Luna cannot verify *Home*, the home trigger won’t activate.

### Automations

Open **Settings → Profiles and automation → Automations → Add automation**. Give it a name, choose **When** and **Then**, and save. Turn on **Switch automatically** here or on **Profiles and automation**. Both screens control the same setting, which enables profile conditions and automations while Luna Net is running.

| Goal | When | Then |
| --- | --- | --- |
| Use the home profile | Choose *Home* under **Trusted network** | **Switch profile** to the home profile |
| Reach home while away | Choose *Home* and enable **Outside this network** with **Any connection** | **Turn on a VPN or Tailscale** and select the tailnet |
| Use a specific VPN while streaming | Choose the player under **While an app is open** | **Use VPN as default** and choose a server. Under **Timing and priority**, set **Restore after closing app** to five minutes |
| Tighten the firewall on unfamiliar Wi-Fi | **Unrecognized Wi-Fi** | Switch to a stricter profile or enable a block rule in a particular profile |

All selected conditions must match. Combine an app, network, time window, screen or lock state, power, metering and roaming. App conditions need **App state access**. **Outside this network** requires a known mismatch. **Unrecognized Wi-Fi** also covers Wi-Fi where Luna cannot verify any saved network, including when Android hides a reading. Use a restrictive action for that case.

- **Priority** starts at 1. The first eligible profile action wins. Otherwise Luna checks profile conditions in order, then uses **When nothing matches**. Actions for that profile and actions for any profile can run together. When actions disagree about a rule, connection or default, the higher one wins.
- **Turn on** makes a connection available for routing. **Use VPN as default** also changes where unmatched traffic goes. For just one app, create a routing rule for that app and automate turning on its VPN. Turning off a connection leaves its configured fallback or block policy in effect. **Mute Activity notifications** keeps matches visible in Luna.
- **Start after** requires a continuous match. Reopening the app during a closing delay cancels the countdown. Other conditions must still match. **Maximum time active** starts when the action wins and prevents it from running again until its conditions reset.
- **Pause automation** or pick a profile manually to use saved settings. Choose **Resume automation** to start checking again. Network and Rules show which switches an action controls. Pause automation to edit those switches. Temporary actions leave the saved profile intact. Global protections apply throughout.
- **Automation history** shows the last 150 decision changes, including missing readings and priority conflicts. Clear it at any time. Stopping Luna Net clears it and all timers.

## Rules

Open **Your rules → Add rule** to choose a routing, blocking, DNS or bandwidth action. **More targets** adds criteria such as a destination group or country. **Conditions** narrows when the rule applies.

Search across folders or tap the sliders to filter by status, action, scope, folder and selected app. Combine filters to find, for example, disabled website blocks for a browser. Results keep their original priority numbers.

A new rule starts at the top. With two or more rules, tap the up/down arrows (**Reorder rules**) to see the full order across folders. Drag a handle to move a rule, or tap it to enter a position or choose **First** or **Last**. From a filtered list, use **⋮ → Set priority** on the rule. Moving a rule leaves its folder unchanged.

Open a rule’s **⋮** menu and choose **Duplicate rule** to edit a copy. Saving adds it at the top with its own priority, in the same folder. **Delete rule** opens the same confirmation as the editor. You can preview the impact before removing it.

Luna applies every matching rule in order. For example, you can send an app outside the VPN and use a later rule to block that app from a specific IP.

- A block wins over a route. **Local network only** blocks nonlocal destinations. A DNS block applies to lookups. Any matching **Skip filter lists** setting skips lists, while firewall blocks still apply.
- If rules choose different connections, the earliest choice and its backup have priority. The same priority applies separately to DNS. **Use the default connection** chooses the profile route, including automatic Tailscale routing where applicable.
- To try a specific VPN first and then use whichever default is current, choose **If that fails → Use the default connection**. If you change the default later, this rule follows it. Luna skips routes already tried and stops after this backup. A default that allows regular internet can send traffic outside the VPN. For a saved device, **Follow saved device paths** uses only that device’s other available paths.
- Each matching [bandwidth limit](#bandwidth-and-priority) applies. The first matching rule that sets traffic priority wins.
- **More options → Later rules** defaults to **Keep checking**. Choose **Skip when this rule matches** to make an exception to later rules, including later blocks.
- **Skip when a condition fails** stops before applying this rule if a condition such as a schedule, service or device state fails. Both stop options only affect traffic that matches the selected apps and destinations. Disabled and expired rules never stop processing. Earlier decisions, profile restrictions and filter lists still apply unless lists were explicitly skipped.

For example, use these rules in order to give Firefox a private exception and restrict Home Assistant to one server.

| Priority | Match | Route |
| --- | --- | --- |
| 1 | Firefox and the home server IP | Personal tailnet |
| 2 | Firefox | Netherlands WireGuard |
| 3 | Home Assistant and the home server IP | Personal tailnet with **Skip when this rule matches** |
| 4 | Home Assistant | Block |
| Default | All remaining traffic | Switzerland WireGuard |

- Give a rule a name and optional description or let Luna Net name it. Open **Description, icon and folder → Rule icon** to choose a symbol or an installed app’s icon. **Automatic** uses the first selected app when available. Changing the icon leaves the app selection alone. Use **Folders** to create a folder or move several rules. Deleting a rule folder keeps the rules and their priorities.
- **Add rule → Change DNS only** lets you choose where matching DNS lookups go without changing the route for other traffic. Turn off **Use profile DNS backup** to keep a private name on the selected resolver path.
- To give a name an address yourself, [add a local DNS answer](#local-dns-answers) or [import a hosts file](#import-a-hosts-file).
- To bypass the VPN for several apps **or** specific IPs, choose **Add rule → Choose a connection**, enter the apps and addresses, choose **Any list (OR)** and select **Regular internet · no VPN**. Use **All lists (AND)** to restrict the rule to those apps visiting those addresses.
- Tap **ⓘ** next to a field for syntax. `192.168.0.0/16` matches addresses beginning with `192.168.`. `local` covers private and link-local addresses. `example.org` includes its subdomains, `*.example.org` matches just the subdomains, and `=nas` matches only the exact name. `?` matches an unidentified app.
- **Add rule → Block by country** matches any selected country. For routing, use **Choose a connection → More targets → Destination countries**. Countries narrow the other targets, even with **Any list (OR)**. The match uses the public destination IP. Private addresses and DNS lookups are excluded. **Unknown country** matches public IPs without a country in the offline file.
- Combine network, Wi-Fi name, time, app activity, ports and protocols with [shared groups and schedules](#groups-and-schedules) and [device or VPN conditions](PROTECTIONS.md#device-and-connection-conditions). All selected conditions must match. A rule can also expire.
- Under **Conditions → Trusted network**, choose a [saved network](#trusted-networks) and **On this network** or **Outside this network**. Outside includes mobile data and Ethernet. If the result is unknown and the rest of the rule matches, Luna blocks the request.
- **Tools → Test a rule** calculates the decision without sending traffic. Inspect matching rules, stops, lists, route candidates and the effect of a failed connection. Open an event in **Activity** and tap **Rules** to see its matches and why processing stopped. **Routing and firewall** shows the connection attempts. For very large sets of matches, history keeps about 64 KiB of rule labels per event along with the total count and deciding rule. The simulator lists all matches.

### Bandwidth and priority

To keep cloud backups from crowding out a video call, open **Rules → Your rules → Add rule → Bandwidth and priority**.

1. Set an **Upload limit** a little below your usual upload speed. For a connection that reliably uploads at 10 Mbps, try 9 Mbps. Leave **Download limit** blank. Turn on **Apply to all traffic** and save.
2. Create a second bandwidth rule for the calling app. Choose **High** under **Traffic priority** and leave both speed fields blank. Save the rule.
3. Start a call and a backup. Open **Activity**. **Waiting for bandwidth** means the transfer is queued. **Speed limited** means it spent time waiting. Open the event to see the limits, priority, rule names and accumulated upload and download waits.

A limit belongs to the rule. All matching apps and connections share it. To limit only the backup app, create just one rule for that app. To share a limit across an entire VPN, choose the VPN under **Apply bandwidth controls on** and select **Apply to all traffic**. You can also select a provider, folder or direct traffic. Luna checks the connection actually used, including a backup. The selector leaves routing and DNS choices alone.

Every matching limit applies. If an app has a 5 Mbps limit within a 9 Mbps shared limit, it can use at most 5 Mbps and competes with other apps for the 9 Mbps. A blank field adds no limit in that direction. **Mbps** and **kbps** measure bits per second. **MB/s**, **kB/s** and **B/s** measure bytes per second. 8 Mbps equals 1 MB/s.

**High**, **Normal** and **Low** give competing apps more or less of a shared limit. **Inherit** lets another rule choose. Without a choice Luna uses Normal. If the limit has room, any one app can use it all. Priority by itself leaves transfer speeds unchanged. The editor warns when the profile has no enabled, unexpired speed limit. You can save anyway and find these rules again under **Rules → Review → Priority without a speed limit**. Make sure the priority rule and the limit cover the same traffic. See [how Luna shares bandwidth](PROTECTIONS.md#bandwidth-and-priority).

Use **Tools → Test a rule** to check which limits and priority would apply. A test sends no traffic and cannot predict wait times. For a daily, weekly or monthly allowance, use [data budgets](#data-budgets).

### App traffic rules

Open a rule and expand **Conditions → App traffic and budgets**. Choose either condition or use both together.

- **Count per app** checks each app separately. Choose uploads, downloads, total data or connections opened. Set the threshold and select **Last minute**, **Last hour**, **Last 24 hours** or **Today**. Today starts at local midnight. TCP and UDP connections count once when opened. DNS lookups contribute bytes only.
- **Budget exhausted** checks the total for a whole [data budget](#data-budgets). Pick an existing budget or **New budget**. The rule can target different apps and networks from those that used the allowance. A disabled budget never matches.

For example, to block new mobile connections from a backup app once it uploads 100 MB over mobile data today, choose that app and **Block**. Set **Network** to **Mobile data**. Under **Count per app**, choose **Upload**, **100 MB**, **Today** and **Count traffic on → Mobile data**. The first network choice limits where the rule applies. The second limits which transfers count.

Counting starts when Luna monitors that app, period and network in the active profile. Earlier History stays separate. A threshold affects new requests. Existing transfers can continue. To stop a transfer at a limit, use **Block at the limit** on a budget. If an otherwise matching rule needs an unavailable count, Luna blocks the request.

In **Tools → Test a rule → Test conditions → App traffic and budgets**, try values below and at the threshold. A test amount applies across all byte counts, networks and periods. **All enabled budgets** lets you simulate exhaustion across the profile. These tests leave counters unchanged. Check **Activity → the event → Routing and firewall** for the recorded decision.

### Local DNS answers

Use the same name for a service on home Wi-Fi and through Tailscale elsewhere. For example, to open `jellyfin.home` on either network, create the away rule first. Each new rule starts at the top.

1. Open **Rules → Add rule → Local DNS answer**. Enter `jellyfin.home` and choose **Fill address and route from Tailscale**. Select the server and save. This copies its current addresses and picks its tailnet. Update the rule if the addresses change.
2. Add another local answer for `jellyfin.home`. Enter the LAN address, such as `192.168.1.42`. Set **Route for connections** to **Local network only** and enter your home **Wi-Fi name** under **Conditions**. Enable Wi-Fi name access in Settings if needed. Save this rule above the first.
3. In **Tools → Test a rule**, select **DNS lookup**, enter the name and set the service port and protocol under **Connection after DNS**. Compare home Wi-Fi and mobile data. **After DNS** shows the separate connection decision for each local or known MagicDNS address, assuming Luna can identify the name. This test sends no traffic.

The shortcut matches an exact name by default. Use `*.example.org` for subdomains. You can also open a successful DNS lookup in **Activity → Create a rule → Use as local DNS answer**. Check the addresses before saving.

Luna can return up to eight IPv4 and IPv6 addresses. A question for a missing address family or another record type gets an empty answer. The device handles the lookup locally. Choosing a connection route is optional. Firewall rules still apply, and apps may keep using previously cached addresses.

An enabled, unexpired local answer reserves the name for **every app in that profile**. If its conditions fail, another DNS rule targeting that name can supply an answer, choose a resolver or block it. Otherwise Luna blocks the lookup, even if an app-wide rule selects a DNS server. Disable the local rule to release its names. See [DNS protection](PROTECTIONS.md#dns-protection) for limits.

### Import a hosts file

Open **Rules → Add rule → Import a hosts file** and select a UTF-8 text file up to 2 MB. Put an address first, followed by one or more exact names. Repeat a name to give it additional addresses.

```text
192.168.1.42 jellyfin.home media.home
fd00::10     jellyfin.home
0.0.0.0      ads.example.org  # Block this lookup
```

Review the names, choose a folder and decide whether the rules should run first and start enabled. Names with the same answer share one editable rule. The import accepts up to 50,000 names and 2,000 distinct answers. It skips common system aliases such as `localhost`. Loopback addresses, `0.0.0.0` and `::` become DNS blocks. To block a connection that already knows the IP, use a firewall rule. For regularly updated lists, use [Filter lists](#dns-and-filters).

### Global protections

To keep a browser off regular internet even if you change profiles, open **Rules → Firewall → Global protections → Add protection**. Give it a name, choose **VPN or Tailscale only**, select the browser and save. Use **Network** or a routing rule to choose which VPN it should use. If you switch to a profile that sends the browser directly, Luna blocks that request.

- Choose **Direct only** for an app that should never use a tunnel. **Local network only** also limits destinations to private and link-local addresses. To keep a service on one work VPN or tailnet, select that specific connection.
- Use **Block public DNS servers** for names that should only go to a private or link-local DNS address or MagicDNS. Configure the intended resolver in Network or a DNS rule. This checks the resolver address for lookups Luna handles. A private resolver can forward questions elsewhere.
- Selecting apps and destinations limits the protection to those apps **and** a listed website **or** IP address. Websites can match DNS questions and [visible connection names](#website-rules). IPs match connections. If Android can’t identify an app, Luna applies all protections matching the destination. Use **Apply to all traffic** to cover every app and destination.
- **Preview traffic** compares the change against History. A protection can veto any route, including backups. Turning on a protection never starts a VPN or grants access. Check **Routing and firewall** in Activity to see what was restricted. Group History by **Global protection** to find related events.

All matching protections must allow the route. Priority, stop conditions, approvals and filter exceptions cannot override them. Disable or remove a protection here to lift it for all profiles. See [scope and limits](PROTECTIONS.md#global-protections).

### Simulate failures

1. Open **Tools → Test a rule** and enter the app and destination. Test the connection and its DNS lookup separately.
2. In **Simulate failures**, combine disconnected VPNs, unavailable Tailscale private routes, DNS timeouts and a change of network. For example, turn off your primary VPN and switch to mobile data.
3. Optionally choose an **Expected result**. **Never go outside a VPN** allows traffic to stop. **Use a VPN** requires an available tunnel. **Block by policy** requires an explicit denial. Tap **Apply to test**, then **Run test**.
4. Review the route, remaining backups, DNS attempts and any protection that restricted the choice. **Compare with History** tests the scenario against other events. The app never sends those requests again.

For a simulated Wi-Fi connection, expand **Trusted networks** to set each result to **On this network**, **Outside this network** or **Unavailable**. Typing a Wi-Fi name alone leaves the checks unavailable.

The same controls are available in rule and configuration previews. Only the second side of a comparison gets the simulated failures. The chosen profile stays fixed. A simulation models configured paths using available evidence. It cannot verify reachability, predict a remote response or reconstruct a missing network map. Use **Reset simulation** to clear the test conditions.

### Interactive firewall

To try this with one app, open **Rules → Firewall → App overrides**, choose the app and select **Ask first**. Leave the profile default **Off**. Other apps continue using their existing rules. The profile default can also cover selected apps or all apps. An override takes priority, including **Off**.

| Unfamiliar traffic | What happens after routing rules and filter lists allow a request |
| --- | --- |
| Off | Luna uses the selected route and skips interactive decisions. |
| Ask first | Luna waits for your answer unless a saved or temporary decision matches. |
| Block unless approved | Only requests matching an approval can proceed. No prompts appear. |

Open the notification or tap the shield with a count to review waiting requests. Each shows the app, destination, network, protocol, port and intended route. With app lock enabled, unlock Luna to see details and respond. Tap the profile default to set the wait for all prompts, including app overrides. The default is **Block after 30 seconds**. Choose 5–120 seconds and either **Block** or **Allow once**. The timeout still applies with notifications disabled.

- **Allow once** or **Block once** answers the current request and matching retries already waiting. Approving a DNS lookup once can cover one matching connection from the same app within 15 seconds.
- **Always allow**, **Always block** and **Temporary decision** open a review. The starting scope is the app and exact website, or the IP when no name is available. Pick a group to cover several apps or add a schedule to limit the hours. All selected fields must match. For example, restricting an approval to a TCP port excludes a separate UDP DNS lookup. A network operator can serve many unrelated sites.
- **Trusted network** narrows a decision to requests on or outside a saved network. The review offers only choices that match the waiting request.
- **Saved decisions** lets you search, add, edit and remove decisions. A block takes priority over an approval. **Temporary decisions** last 5 minutes to 24 hours and can be ended early. These expire when Luna stops or the active profile or network changes. See [approval limits](PROTECTIONS.md#interactive-approvals).

### Learn an allowlist

1. Open **Rules → Firewall → Learn an allowlist** and choose an app, for example Home Assistant.
2. Choose **Use History** for a past period or **Observe from now** for a week or a custom interval. Use the app normally. You can open an observation early or return when it says **Ready to review**.
3. Review successful lookups and connections. Search by name, address, company or operator. Select destinations, remove unwanted suggestions or add an exact domain or IP. An IP alone does not approve a DNS lookup.
4. Choose **Ask me** for other destinations if you want to try a new one once. Choose **Block** for a strict allowlist. Check **Preview changes**, then tap **Apply allowlist**. This adds the selected approvals and sets an app override in the current profile. Existing decisions still apply. Review broader approvals under **Saved decisions**.

Learning uses available Activity for that app across profiles. It makes no extra requests and never changes how much Luna records. Automatic cleanup and clearing History can remove evidence. When saving is paused, review temporary traffic before stopping Luna. Observation windows stay on this device. Profile copies and settings exports include saved decisions and omit observation windows.

### Groups and schedules

Go to **Rules → Lists & groups → Groups and schedules** or create a group while editing a rule. Each profile has its own groups. Choose up to one of each kind in a rule or saved firewall decision. A folder organizes rules without changing what they match.

- **App groups** let several rules share one list of apps. A rule or firewall watch can also include individual apps alongside the group. A saved decision can target one app or a group.
- **Destination groups** match any listed website or IP range. See [destination groups and network operators](#destination-groups-and-network-operators).
- **Service groups** pair each protocol with its own ports. A group with TCP 443 and UDP 53 matches either pair. It leaves UDP 443 alone. Separate port and protocol conditions narrow the match further.
- **Wi-Fi groups** match any listed exact, case-sensitive Wi-Fi name or [trusted network](#trusted-networks). Adding a plain name alongside a trusted network lets that name match on its own, even if the access point differs. **Outside these Wi-Fi networks** requires every member to be ruled out.
- **Schedules** match any of their time windows in local time. Leave the hours blank for a whole day. A Friday window of `22:00-06:00` starts on Friday at 22:00 and ends on Saturday at 06:00. The end minute is excluded.

For example, select a *Streaming* app group, choose a VPN, then open **Conditions** and choose **Outside these Wi-Fi networks** for a *Home* Wi-Fi group. Add **Device and connection → Network cost → Metered** to limit the rule to metered networks away from home. Use **Tools → Test a rule** to try different conditions.

In **Activity**, open the app filter and choose **App group** to show or hide its members. A saved view and its alerts follow the selected group even when you switch profiles. Editing a group shows its uses and lets you preview changes before saving. Remove references before deleting a group. Group edits preserve rule priority.

### Check another app’s activity

To stop downloads while a video calling app is in the foreground, make a block rule for the download app. Under **Conditions → App activity and time → Check another app**, select the calling app and choose **Foreground**. **App making the connection** still refers to the download app. You can use the same condition with routing and DNS actions. To remove the check, choose **Last observed activity → Clear condition**.

Turn on **Settings → Permissions and app lock → App state access** and allow Android usage access. Luna uses the last resume or pause Android reported. A call can continue after you leave the foreground. If the reading is unavailable, Luna blocks otherwise matching traffic. See [limits of app observations](PROTECTIONS.md#observing-another-app).

Try **Foreground**, **Background** and **Unavailable** in **Tools → Test a rule → Test conditions**. A History preview uses only observations recorded with each event.

### Destination groups and network operators

Put related names, IPs, ranges and subnets together. For example, use **All lists (AND)** with an app and a group of home servers. DNS lookups match a group by the name being queried.

**Destination network operator** uses the local ASN database. Enter one exact operator per line, ignoring case, or list network numbers such as `AS64501` and `64502`. If you fill in both, both must match. Use `?` for a public IP missing that field. Operator conditions apply to public connections and exclude DNS lookups. The **Company** of a domain can differ from the operator of the network hosting it.

### Preview a rule change

Open a rule and tap **Preview changes** above **Save rule**. For example, if a browser goes outside the VPN, preview a rule that blocks it from one IP. Tap **Newly blocked**, search for the browser, then open a connection to see which rule wins. **Matching rules** shows the order on each side, including rules with identical names. **Recorded event** shows what actually happened.

- Start from **Activity → connection → Create a rule** to check that event first. Use **Compare with** to widen the search. A preview opened from Rules starts with the last seven days.
- Try **Enabled after saving**, **Set priority → Preview changes** or **Remove rule → Preview removal**. Back returns to the draft. The switches in the rule list and dragging a rule to a new position still apply immediately.
- **New traffic outside the VPN** includes regular internet, local routes, DNS and backups. One event can appear in several groups. **Changed events** counts it once. **Rule changes** includes changes to matching rules, stops and interactive approvals even when the route stays the same. Previews use saved decisions and show when a request would need an answer.

Luna compares the saved profile and the draft against the same snapshot of individual events, including any temporary activity still available. Both use the selected profile’s rules and filter lists, even for events recorded under other profiles. The comparison runs locally without sending requests, reading packet contents, saving the draft or adding to History.

The preview uses the event’s time, the recorded time zone for schedules, and the original country match when available. Otherwise a country rule can use the current offline country file. Website decisions can use an unambiguous DNS match or a name checked before forwarding. A name discovered later in the connection stays in the recorded event.

**Unknown** explains missing evidence, such as an opening message Luna never checked, unavailable app state or an unrecorded automatic Tailscale match. Device and VPN conditions also need readings from that event. Luna records VPN status only for VPNs that enabled rules check, so a newly added status condition may be unknown for past traffic.

Results describe the configured route and backup. Server availability, the fastest member of a group, the phone’s LAN routes and successful delivery can vary. Each event is checked independently. Blocking a DNS question in the preview leaves the recorded inputs for subsequent connections intact.

### Review saved rules

**Rules → Review** checks enabled, unexpired rules across every folder, even with an empty History. If there are several kinds of findings, use **Show** to narrow the list. Tap a listed rule to edit it. For example, a browser rule with **Skip when this rule matches** can prevent a later browser-and-IP block from running. Review shows both rules and their priorities.

Review checks for duplicates, redundant website names, incompatible Wi-Fi conditions, stops that cover a later rule, competing choices for the same targets and conditions, missing connections, direct exceptions and separate DNS routes. Some choices may be intentional. Partially overlapping conditions can produce other interactions. Use **Preview changes** or **Tools → Test a rule** to examine a particular case.

### Website rules

Use **Website names** to send a site through a particular VPN, allow an exception or block it. For example, enter `news.example` and choose a second VPN. When your browser already knows the IP address, Luna can still choose that VPN from the name in the opening request. Open **Activity → Connection → Routing and firewall** to see the name used and the selected route.

DNS lookups and connections have separate decisions. **Change DNS only** controls the lookup. To prevent a browser that already has the address from opening a new connection, choose **Block** for the website.

Luna can use a recent DNS answer, the first HTTP Host header or a visible TLS or QUIC server name. If the name stays hidden, other rules and your profile default still apply. A connection shared by several sites keeps its original route. For an app that must always use a particular VPN, route the whole app through it and check the backup setting. See [website matching and its limits](PROTECTIONS.md#website-matching).

#### When Luna waits for a website name

Luna can start connecting immediately when rules, lists and interactive approvals do not need a website name. To check a particular service, open **Tools → Test a rule**, select the app, enter the IP address and set the port under **Test conditions**. Run the test and open **Decision details → Website check**. A rule shown here needs the name to decide whether it matches. You can leave the website field empty.

For example, a mail client may wait for a greeting from your home server. If your website rules are meant only for browsers, select those browsers in the rules. The mail client can then connect immediately unless another rule or filter list needs the name. You can also make a specific exception for an app, server IP and port using **All lists (AND)** and **Skip when this rule matches**. Place it above the rules you intend to skip. This skips later blocks too. Filter lists still apply unless you explicitly skip them.

### Domain categories and companies

Choose **Rules → Add rule → Block a category or company**. For other actions, open **Choose a connection** or **Custom rule** and expand **More targets → Domain category or company**. You can also start from **Create a rule** in an Activity record.

- Pick a category, a company or both. For example, choosing **Google** and **Mobile analytics** restricts the rule to domains with both labels. **View domains** shows the directory entries before exceptions. A more specific entry takes priority over its parent.
- **Except these domains** accepts the same syntax as **Website names**. An exception skips just this rule. Other rules and filter lists still apply. The company and category limit every combination of app, website and IP lists, including **Any list (OR)**.
- Categories and companies use the same [website matching](#website-rules) as individual names. Broad categories can include shared services such as push notifications. Check the directory and try **Tools → Test a rule** before enabling a broad block.

### Private devices and failover

**Network → Automatic Tailscale routing** covers all selected Tailscale networks in the current profile. You can also open it through **Automatic routing** on a Tailscale network. The switch takes effect immediately. When it’s on, Luna uses a matching device or approved subnet after explicit rules and before the profile default. Turning it off keeps explicit routes and backups in place.

Tap a device here or under a network’s **Devices** to see its live link, activity for a saved device and routing options. **Test route** and **Test DNS** simulate a request using the profile’s rules. For a device with both address types, choose **Test IPv4** or **Test IPv6**. Expand a shared subnet to test its route or create an exception for that range.

If two accounts claim the same destination, choose **Create exception** on the intended device. The rule starts with its IPs and exact MagicDNS names when available. Review it before saving. [Private network protection](PROTECTIONS.md#private-devices-and-tailscale) explains which destinations stay blocked after a restart and how to forget an old one.

If the server has separate local and Tailscale IPs, use [saved device paths](#saved-devices-and-services). If a Tailscale subnet router advertises the same IP you use at home, choose **Regular internet · no VPN** or **Local network only**, then a Tailscale backup under **If that fails**. Pick a named network or **Auto-match a Tailscale network**. Automatic matching requires exactly one connected tailnet advertising the device or subnet. These backups work independently of **Automatic Tailscale routing**.

When only Tailscale has a route to that private address, Luna Net skips the direct attempt. With a matching local route or unknown route information, Luna Net tries direct first. A failed TCP connection or a two-second timeout can trigger the backup. Unanswered UDP packets are never replayed. To reduce the risk of reaching a different device at the same address, restrict the direct rule to a [trusted network](#trusted-networks) with access point checks.

## DNS and filters

**Network → DNS → Use the requesting app’s connection** sends ordinary DNS lookups through the app’s selected route, using that connection’s DNS servers. A browser routed through Proton can keep Proton DNS while a private name uses Tailscale MagicDNS. Android sometimes resolves names on behalf of apps and supplies only a system identity.

- Luna Net reads standard DNS questions and replies already crossing its VPN interface. Passive matching adds no lookups. App-managed encrypted DNS and Android Private DNS can limit visibility. IP, port and app rules still work with the available information.
- TCP and UDP port 53 use the configured resolver. A DNS override can change the resolver or its route independently. If resolution fails, only an explicit DNS backup can change the route. A valid DNS error response goes back to the app unless an answer check blocks it.
- **Rules → Lists & groups → Filter lists** accepts hosts files, domains, simple `||domain^` entries, IPs, CIDRs and ranges. An allowlist overrides list blocks. Explicit firewall blocks still apply.
- To update a list automatically, choose a public HTTPS URL and download route, download once and enable daily updates. The list and profile must be active. Downloads reject redirects and private endpoints, stop at 4 MiB and keep the existing list on failure.

### DNS servers and backup

Open **Network → DNS**. Choose where lookups go, then open **DNS servers and backup**. Leave the address blank to use the selected connection’s servers or enter the numeric IPv4 or IPv6 address your resolver provides. Use **Change DNS only** in a rule to give particular apps or names a different route or server.

| DNS protocol | What to enter alongside the IP | Default port |
| --- | --- | --- |
| Plain DNS | No other fields | 53, UDP or TCP |
| DNS over TLS | Certificate hostname | 853, TCP |
| DNS over HTTPS | Certificate hostname and HTTPS path, usually `/dns-query` | 443, TCP |
| DNS over QUIC | Certificate hostname | 853, UDP |

For example, if a provider lists `https://dns.example.org/dns-query`, put `dns.example.org` in **Server hostname** and `/dns-query` in **HTTPS path**. Use the provider’s IP for that service. Luna verifies the hostname on the certificate. Leave **Server port** blank unless the provider specifies a different port. HTTPS uses POST and accepts paths of up to 255 characters with letters, digits, slashes, dots, underscores, hyphens and tildes. Query strings, redirects and sign-in pages are unsupported.

**If the DNS servers fail** is independent of the backup for app traffic. You can choose the same connection with a different DNS server, or another connection with its own server. For example, if your network sometimes blocks UDP, try QUIC first and HTTPS on the same VPN as backup. To keep both attempts encrypted, configure an encrypted protocol for **each** server. A blank backup address uses that connection’s own DNS, which can be plain. A custom server can bypass a VPN provider’s filtering. Turn off **Use profile DNS backup** in a rule to keep private names on its selected servers.

Open a lookup in **Activity → DNS records** to see the actual server, protocol, port, time and earlier attempts. **Routing and firewall** shows the route choice. A valid error such as NXDOMAIN ends the lookup. A connection failure or timeout can trigger another attempt within the [DNS limits](PROTECTIONS.md#dns-protection).

### DNS cache

Open **Tools → DNS cache** or **Network → DNS → DNS cache**. Search the current snapshot by app, name or IP. Tap an entry for the answer lifetime, remaining time, source and original lookup when retained. The countdown updates while open. Refresh for new answers.

Luna remembers associations to help identify new connections. It never serves a cached answer in place of a new lookup. Names expire after the shortest relevant record lifetime or five minutes, whichever comes first. Several names can share an IP. In that case a recent name can appear as a hint, but cannot decide the route.

- **Isolate DNS by app** applies to the displayed profile. By default Luna checks an app’s own answers first, then answers attributed to the Android resolver or an unknown app. Turn isolation on to ignore shared answers for connection matching. Shared entries remain visible. Website rules can miss a name if Android resolved it and the connection doesn’t reveal it.
- Clear one entry, a displayed name across apps, one app, shared entries or the whole snapshot. Confirm the scope before clearing. Newer replies, existing connections, Activity and caches in Android and other apps are unaffected.

### DNS answer protection

Open **Network → DNS → DNS answer protection** or **Rules → Lists & groups → DNS answer protection**. Both checks start **Off** in each profile. Start with **Warn in Activity** to see which lookups would be affected. **Block** sends a refusal to the app if the answer fails a check. Tap **Save DNS protection** to apply your choices.

- **CNAME aliases** checks the other names a DNS server returns for the name an app requested. For example, a lookup for `images.example` might point to `cdn.example`. If a filter list blocks that target, Activity shows the alias and the matching list. Enable a domain blocklist under **Rules → Lists & groups → Filter lists** first.
- **Private addresses** checks whether the answer points to a local or private address. This can help prevent DNS rebinding. Home servers, work networks and DNS services that return `0.0.0.0` for unwanted sites can also trigger the check. A warning alone doesn't establish an attack. Luna skips both checks for its own local answers, saved device names and MagicDNS.

In **Activity → All filters → DNS protection**, choose **Warnings**, **Blocked answers** or **Exceptions used**. Open a lookup to see the evidence. A blocked question stays on the phone. A blocked answer means the resolver received the question and Luna withheld the reply.

#### Allow a name temporarily

1. Open the lookup and tap **Add DNS exception** for the app or all apps. You can also open **DNS answer protection → DNS exceptions → Add DNS exception** in the original profile.
2. Choose the check to skip. A **Requested name** exception covers a filter list block on the exact question. A **CNAME alias** exception also requires the exact target. A **Private address check** exception allows private addresses for that name. Use it only for a service you trust.
3. Check **Applies to**. A specific app must be identifiable for the exception to work. **All apps** includes unidentified lookups. Choose a duration and tap **Save exception**. The default is 15 minutes. **Never expires** keeps the exception until you remove it.

**DNS exceptions** shows the expiry time. Open an entry to change, renew or remove it. Each new lookup after expiry follows the current profile policy unless another exception still applies. An exception leaves other DNS checks, explicit blocks and connection rules in effect. A previously cached answer or open connection may continue to work.

To test without sending a query, open **Tools → Test a rule → DNS lookup → Simulate a DNS answer**. Enter the aliases and IPs the resolver might return. A History preview reuses recorded evidence and marks missing or incomplete evidence as unknown. See [what the checks cover](PROTECTIONS.md#dns-answer-checks).

## Activity

**History** combines open and finished connections, DNS lookups, failures and blocks. **Data usage** groups totals by app and network. Tap the usage total to change the time period. Tap the live speeds in History for session totals. Tap the sliders to filter the list in place, then tap them again to hide the controls without clearing selections.

Saved History and Data usage are available while Luna Net is starting or off. Luna loads recent events and daily totals first. The progress bar counts both kinds of saved records. You can browse them as they load. Alerts, bulk searches and cleanup wait for the complete history.

**Home → Activity since start** opens **This session**. Tap **All time** to include earlier activity. After stopping, choose **Show saved history** to leave a session or active-only filter. Other app and destination filters stay in place.

Tap the down arrow beside the filter tabs to search by filter or option, such as `Wi-Fi` or `NXDOMAIN`. Choose **All filters** beside the category tabs or in **⋮** to edit several filters together and set **Group by** and **Sort by**. The event count updates as you edit. **Apply** updates the list and Back cancels an unfinished edit. On the list, Back undoes filter changes newest first. Applying a whole page counts as one change. Opening a group or related activity starts a separate view with its own filters.

Choices within a filter such as Wi-Fi and mobile data include either choice. Separate filters work together. For example, select **Blocked**, **Wi-Fi** and **Match specific values → Port → 853** to see only those blocked attempts on Wi-Fi.

| To see | Choose |
| --- | --- |
| Connections still open | **Active now** |
| Open connections and events completed in the past five minutes | **Time period → Active or just finished** |
| Activity since the most recent start | **This session** |
| Traffic from selected apps | **Apps → All apps → Show only** |
| Public destinations outside a tunnel | **Route → Public IPs without VPN** |
| Private and link-local destinations | **Destination address → Local addresses** |
| Connections that used their backup | **Failover → Backup used** |
| Background uploads | **App activity → Background** and **Data transferred → Has uploads** |
| DNS timeouts, missing names or other replies | **DNS response** in the sliders or **All filters → Domains → DNS response** |
| Counts for each kind of DNS reply | **Group by → DNS response** |
| Traffic to selected countries | **Country** in the filters, then tap a chip or open **All countries** |
| An IP, port, rule, network operator or AS number | **All filters → Match specific values** |
| Domains in a particular directory | **All filters → Listed in** |
| Cities, regions and tracker details | Install the relevant [offline database](#offline-databases), then use **Match specific values** or **Group by** |
| Traffic on a world map | **History → ⋮ → Traffic by country** |
| Other apps contacting the same address | Open a record and expand **Related activity** |

Tap an event for the route, applied rules, attempts, timing, packets and captured bytes. **≈** marks an inferred name. **Blocked** indicates a policy decision. **Failed** indicates an unsuccessful attempt. Use **Create a rule** to act on that record. Back restores your position and open sections.

The icon beside **DNS lookup** shows the outcome. Open the lookup to see what the icon means. A local refusal also shows **Blocked**. You can combine several DNS responses with an app, time period or other filters.

In **Raw bytes (hex)**, tap a byte or its character to highlight both. Drag across rows to select a range, then drag either underlined end to adjust it. Tap an offset to select a row or swipe up and down in the offset column to scroll. **Expand bytes** opens a full-screen view with larger text. Use **#** to enter an exact range, the magnifier to find text or hex, and the copy icon for hex, text, Base64 or formatted rows.

Open **Packets → Inspect packets** and pick a packet. Expand **Packet fields** and tap a field to select its bytes in hex and ASCII. On a TCP connection, use **TCP analysis** in the packet list to jump from a handshake step, reset or possible retransmission to the packet itself.

- **Follow TCP stream** in the packet list shows sent and received data together. Choose **Text**, **Hex** or **Both**. Tap a section to see its source packet, or use **Show in TCP stream** from a packet with data. If the connection is still active, reopen the stream to include newer packets.
- **Search captured data** in a record searches every page of sent and received application data. Use **History → ⋮ → Search captured data** to search across the filtered results. Both accept text, hex or a regular expression. Tap a match to select the bytes and jump to the TCP stream when available.
- **Find on this page** (the magnifier in Raw bytes) searches just the displayed page or packet for text or hex. **Copy** puts the selection or the whole page on the clipboard as ordinary text.
- **Protocol details** on a TLS connection compares the client’s offers with visible server choices. Expand the lists for cipher suites, extensions and any readable certificates.

[Interpreting captures](CAPTURE_COMPARISON.md) explains name evidence, packet and payload totals, HTTP inspection, encryption, and the differences between PCAP, HAR, JSON and raw exports.

### Data budgets

To share a monthly mobile allowance between two streaming apps, open **Activity → Data usage → Data budgets**. Choose the profile to edit, then tap **New budget**.

1. Name it *Streaming*, enter **5** and select **GB**. Under **Reset schedule**, choose **Monthly** and enter your billing day. Resets happen at local midnight. A day missing from a shorter month moves to its last day. You can also reset daily or on a chosen weekday.
2. Under **Traffic to count**, choose **Selected apps** and pick both apps, then choose **Mobile data**. You can also choose all apps, a single app or a shared app group. Network choices include Wi-Fi, all networks and networks Android marks as metered.
3. Leave **Route** at **All routes** or narrow it to direct traffic, a VPN, a Tailscale network, a WireGuard provider or a VPN folder. Luna counts the route that actually carries the transfer, including a backup.
4. Turn on **Warn before the limit** and enter **80** for a warning at 4 GB and a limit notice at 5 GB. Turn on **Block at the limit** to stop matching transfers and block new ones until reset. Other apps and routes remain subject to their own rules. Tap **Save budget**.

For a shortcut, open an individual daily total and tap **Create data budget** to start with its app and Wi-Fi or mobile network. **Use Data usage filters** in a new budget copies compatible app, network and route selections.

**Data budgets** shows used and remaining data, the next reset and a projection based on the average rate since counting began. **View activity** opens retained History for whole days, using current names and app selections. History can’t filter by metering or VPN folder.

**Reset counter** clears this budget’s count and keeps the scheduled date. Changing the schedule clears the count after confirmation. Editing filters or the limit keeps it. Turn off **Enable budget** to pause counting, warnings and blocking.

Warnings apply to each budget’s combined total. A transfer that crosses both thresholds between updates can produce just the limit notice. Turning off warnings silences both notices. Android notification settings affect delivery. Counting and blocking work independently of notifications and [saved view alerts](#saved-views-and-alerts).

**Check your provider’s balance for billing.** Luna counts forwarded app data and upstream DNS while the profile runs. VPN overhead, Luna’s tools and traffic outside Luna can make the provider’s total different. Leave a margin below your allowance. See [what counts and when blocking applies](PROTECTIONS.md#data-budgets-and-app-traffic).

### Capture files

1. Go to **Tools → Capture files → Open capture**. Choose a PCAP or PCAPNG file. You can use a file from **Record live packets**, a History export or another recorder.
2. Search for a name, IP or port. The filter icon lets you combine protocol, outcome and interface, then sort by traffic, packet count or time. Tap a flow to inspect packets, follow a TCP stream or check related DNS traffic in **Linked flows**.
3. Tap **Compare** and choose another file. Luna treats the first file as **Before** and the second as **After**. The swap icon reverses the comparison. For example, choose **Group by → DNS question**, then **Only after** to see new lookups. Open a result and select a flow from either side to inspect its packets.
4. Back returns to the files. Use **A** and **B** to switch between them. Tap a filename to see skipped frames, replace a file or close it. Closing **Capture files** releases both working copies and leaves the originals intact.

Files stay separate from Activity. For format support and limits, see [Reading capture files](CAPTURE_COMPARISON.md#reading-capture-files).

### Linked activity

Open a DNS lookup in **History** and expand **Linked activity**. Tap a connection to see the address the app contacted, its route and the timing of the transfer. From a connection, you can also follow the link back to a retained DNS lookup. **≈** marks a possible link. A shared address or a nearby retry can belong to a different request.

Use **Follow TCP stream**, **Read HTTP requests** or **Inspect packets** when the corresponding data is available. Back returns to the previous record. Tap the refresh icon to check for later attempts. Use **Bookmark linked events** beside it to save the current event and its listed matches together, including possible links. Use **Related activity** for a wider search, such as every event for the same app or destination.

### Bookmarks and investigations

A **saved view** remembers how to filter Activity. A **bookmark** keeps a copy of an event and its available captured data. An **investigation** groups bookmarks under a name and optional notes.

1. Open a connection or DNS lookup and tap the bookmark icon. Add a note, tags or an investigation, then tap **Save bookmark**. For several events, filter History first and choose **⋮ → Bookmark results**.
2. Open **Activity → Bookmarks**. **All bookmarks** includes every saved event. Search by app, destination, note, tag or investigation name, or use the filter icon. The menu also lets you search captured data.
3. Tap **Investigations** to open a group or create one. Use **Choose bookmarks** to add or remove events from that group. A bookmark can belong to several investigations and uses one copy of its captured data. **Unfiled** shows bookmarks with no group.
4. Choose **⋮ → Export bookmarks** to export the matches. **Bookmarks (.json)** includes events, notes and tags. **Investigation (.zip)** adds the available packet files and application bytes. Choose a specific investigation first to include only its name and investigation notes. Bookmarks shared across investigations have one shared note and set of tags. Both exports are unencrypted.

Bookmarks survive **Stop**, automatic cleanup and **Clear history**, even if saving new activity is off. Open connections are saved as snapshots. Later traffic and newly linked records aren't added automatically. Links inside Bookmarks use saved copies, so bookmark both ends of a link to keep it available.

- **Delete one investigation** by tapping the trash icon beside its name or inside the group, then confirming. Only the group and its own notes are deleted. Its bookmarks, their notes, tags, captures and any other group memberships stay saved.
- **Delete a saved copy** by editing it and choosing **Remove bookmark**. This removes it from every investigation. To clear all saved copies and groups, use **All bookmarks → ⋮ → Delete all bookmarks and investigations**. Neither action deletes the original events from History.

### Network reports

Tap an **app icon** in Activity for its report. Tap the rest of the row to inspect that event. **Activity → Reports** (the chart icon on narrow screens) appears when History has events. Use it to search by app, company, network operator or autonomous system number (ASN). The report starts with Activity’s time period and includes all retained History for that subject in the period. Other Activity filters stay on the list. Daily usage totals can outlive the events available for reports.

**Partial results** include the events available when you opened the report. Tap refresh to include more as they load. The report updates automatically when loading finishes and you close any open list of contributing events. Comparisons and recurring patterns need the full history.

- Tap the data total for all events. Select a bar and tap the list beside the interval for just that part of the chart. Data uses the same timing as [view statistics](#saved-views-and-alerts). Refresh the report to include new activity.
- Open a highlight, app, destination or breakdown to see the contributing events. **Direct internet** counts active or completed direct traffic to public IPs. **Routes** also shows local traffic and unsuccessful attempts. **Matched rules** can count a request under several rules. **Rules and approvals** shows the current profile’s settings for that app.
- **Companies** and **Services** use domain classifications. **Network operators** and **Autonomous systems** use the network behind a destination IP. A hosting provider can carry many unrelated services. Ghostery and Tracker Radar provide separate company views when installed. **≈** marks results that include names inferred from DNS.
- **Watch traffic** creates a saved view and alert for future matches. Review the scope and time period before saving. An alert from a recurring pattern watches traffic to that service at any interval.
- **Create rule** opens an editable draft. Choose the action and review the targets before saving. A tracker directory without a matching rule field supplies the observed names. When you start from an outcome such as a block, choose a destination first. To change routes after an app uploads a given amount, add an [app traffic condition](#app-traffic-rules).

#### Direct traffic and DNS routes

Open **Activity → Reports** for all apps. Open an app or organization report first to limit the results to that subject. Choose the time period, then tap a group to see the events behind it. Use **Watch traffic** to keep the selection as a view with an alert.

**Outside the VPN** shows when apps used the phone’s regular network, including both internet and local devices. The firewall still applies. Group by **App**, **IP outside the VPN**, **Profile** or **Rule** to see who used it.

For public IPs, **Routing rule** means the rule selected the route. **Profile default** also covers a rule that kept the default. DNS choices and backups have separate groups.

**Attempts only** shows pending DNS requests and unsuccessful direct attempts, including those followed by a successful VPN connection. The event shows its final route and byte counts. Those transfers stay out of the direct traffic totals. A backup that Luna skipped without trying it does not count as an attempt.

**DNS routes** groups each lookup by its last recorded route, resolver and transport. MagicDNS and local refusals appear separately. Group by **DNS choice** to see why Luna chose the path, or by **DNS retry or backup** to distinguish another server on the primary route from the configured DNS backup. **DNS response** shows outcomes, including timeouts.

Open a lookup and expand **Routing and firewall** for the DNS choice, rule and backup. When the requested DNS path differs, **App route at lookup** shows what the routing policy selected for that request. Check a later connection separately. **DNS records** shows the last server and up to eight earlier failed attempts with their timings. Older events may lack these details.

#### Connection timeline

Open **Activity → Reports → Timeline** or **Protection audit → Connection timeline**. For a specific failure, open the event and choose **Related activity → Connection timeline**. This starts one minute either side of the event across all apps. Use the filter icon to change the interval or limit it to the selected app.

- Compare DNS replies, connections and failures with changes in network, profile, rules and available VPN readings. DNS replies and failures appear at completion. Other connections appear at their start.
- **Repeated attempts** includes multiple attempts inside one event and new attempts by a known app within a minute of a failure at the same destination. These can be separate requests.
- **Protection over time** groups observed forwarding, backup use, service protection blocks and unavailability. Tap a period for the affected apps, first and last observations and any nearby return to forwarding. Active includes direct traffic. Recording breaks, missing history and gaps over 30 seconds separate observations.

#### Compare activity

Choose **Compare activity** to compare two date ranges, the periods either side of an update, or two recorded app versions. On an organization report, choose an app for version and update comparisons. Tap an increase or decrease to inspect the corresponding traffic.

Luna checks for destinations, companies and direct connections absent from the earlier selection. It also shows changes in bytes uploaded per destination and highlights new background use or at least twice as many background events with an increase of three or more. These are totals. Differences in sample length, app usage and how much history survived cleanup can affect them.

Luna records the app version and build when it can identify the release installed at the start of an event. An update time comes from Android’s package information. Earlier entries with no recorded version stay unknown. **History coverage** shows the first and last observed events and flags known gaps, including separate recording sessions. A destination missing from the earlier sample may have been used before. Luna keeps no separate record of activity during a pause.

#### Recurring traffic

Luna looks for at least five visits by the same app to a name or IP, transport and port within a recording segment. It groups requests starting within two seconds of the first request into one visit. Each interval must be at least ten seconds and within 10% of the mean of the first four intervals. DNS lookups are analyzed separately. Failed and blocked attempts, unsuccessful DNS replies, unidentified apps and active connections with no transferred data are skipped.

Open **Timing and data** for the interval range, data transferred, background activity and how often the screen was off or dozing at the start. App state requires app activity access. Android’s interactive state is independent of whether the phone is locked. Regular timing alone cannot establish the purpose of the traffic.

### Saved views and alerts

Set up **History** or **Data usage**, then tap the list icon beside the sliders → **Save current view**. Give it a name. **View icon** offers the same built-in symbols and installed app icons as **Rule icon**. Turn on **Pin to Activity** for a shortcut above the results.

A view remembers the filters, search, grouping, sort order and time choices. *Last hour* moves with the clock. You can change the results you’re looking at without changing the saved view. Use **Update** to keep your edits.

Tap the **×** beside the view name or choose **Saved views → Exit saved view** to return to the default History or Data usage list. This keeps the saved view, its pin and its alerts. Use Back to retrace your previous views instead.

Open **Saved views** and tap the chart beside a view to compare periods, inspect an interval or rank apps by bytes, events, blocks, failures or duration where available. Tap a ranking to open the matching activity. History shows destinations and attributes each connection’s full transfer to its start time. **Active or just finished** uses the end time or the current time for open connections. Data usage uses daily totals and shows routes.

To watch the filters on screen, choose **Activity → ⋮ → Watch traffic**. For a saved view, tap the bell beside it to enable a local alert. Each view has one trigger. Save another view with the same filters to watch for a different change.

| To watch for | Set up the view and alert |
| --- | --- |
| A browser going direct | Choose the browser in **Apps** and **Internet traffic outside the VPN** as the trigger. This includes deliberate exceptions. Local traffic is excluded. For DNS, Luna checks the recorded resolver address when available. |
| An app uploading 50 MiB in the background | Choose **Background** and **Last hour**. Set **Data uploaded** to 50 MiB and enable **Check each app separately**. |
| A first encounter | Choose **New app**, **New domain**, **New IP address**, **New country** or **New network operator**. The baseline is the matching activity still available in the view’s time period. A domain can come from a lookup or an observed or inferred connection name. IP, country and operator checks use connection destinations. |
| Repeated blocks | Choose a minimum **Blocked event count** or **Surge in blocked events**. A surge also requires activity in the previous period and at least twice its block count. |
| A specific rule, tracker or route | Filter for the match, then choose **Any matching event**. **Backup route used** checks whether Luna actually used a fallback. |

Alerts start with new activity. Existing matches establish the baseline. A limit triggers when the total crosses it and can trigger again after the total drops below it. All alerts check individual events, including alerts on Data usage views. Daily totals can cover events that have already expired. **Time between alerts** defaults to 15 minutes. Choose **Every time** for every trigger. Android shows one notification per view and opens the latest matching event after any required unlock.

**Activity → ⋮ → Alert history** lists up to 500 recent alerts. Tap one to open the event. Turning off notifications in Android still allows in-app alerts. Clearing alerts keeps the views and events. Deleting a view or removing an event also removes its alerts. Alerts work while saving is paused. Only references to saved, completed events persist in encrypted storage. Live comparison figures stay in memory. Alerts can only report activity Luna observes and do not change firewall or routing decisions.

### IP locations

Flags in History refer to the destination IP. **Traffic by country** keeps your filters. Tap a highlighted country and its name, or tap a row beneath the map, to see its records. Change the sort order to compare bytes, events or blocks. Private and reserved addresses, unknown countries and DNS lookups have separate rows. An answer containing several IPs counts as one lookup.

Expand **About this domain** to compare addresses in connection records with addresses returned by DNS. A domain may use many servers. IP locations can differ from the operator’s registered country, the server’s physical location and the VPN exit. Luna uses the current offline files for display. **Country at rule check** preserves the result used by a country rule.

Country and network operator data come with Luna Net. Add optional city, region and coordinate information under [Tools → Offline databases](#offline-databases). A country or ASN update rechecks open connections when the active policy uses that database. City data is independent and has no effect on those rules.

### Domain reports

**About this domain** shows the service, company, category and typical use from the offline [AdGuard CompaniesDB](THIRD_PARTY_NOTICES.md#offline-domain-directory) snapshot. Expand it to check the current profile’s matching lists and the apps associated with that name in History. **Related activity** can find other records by service, company or category.

In **History → ⋮ → Ads & tracking by app**, tap an app for services and a service for individual events. The report includes advertising, website and mobile analytics, and telemetry. It counts DNS lookups and connections separately. Category labels describe a service’s typical purpose. They cannot establish what an individual request contained. **≈** marks groups that include inferred names.

Use **Filters → Category** to combine categories or include unclassified names. **Group by** offers category, company and service totals for the selected records. Daily usage totals omit domain names.

### Saving and clearing

- **Save new activity** starts off. You can inspect activity until Luna Net stops. Turn saving on to retain new events, captures and daily totals. Turning it off pauses saving and leaves earlier records available. A connection that spans a pause stays temporary.
- Enabled [data budgets](#data-budgets) and [app traffic rules](#app-traffic-rules) keep separate encrypted counters on this device. Pausing, clearing or cleaning up History leaves those counters intact.
- **How much to capture** defaults to 4 KiB for each direction of application data and each direction of IP packets. Choose a preset, **Custom…** in whole KiB, MiB or GiB, or **No limit** for new connections. Unlimited capture can fill storage before cleanup runs.
- **Automatic cleanup** has separate limits for history and captured data. [Bookmarks](#bookmarks-and-investigations) are stored and deleted separately. **History size** counts event details and daily totals. **Capture storage** counts packet and application bytes. The limits add together. Both default to 128 MiB, for up to 256 MiB of completed activity before database overhead. History defaults to seven calendar days with no event count limit.
- Luna keeps an index of retained events in memory while it runs. On busy devices, **Number of events** limits how large that index can grow. Reducing **Capture storage** alone keeps the same number of events.
- **Keep captures for** defaults to **Same as history**. Choose a shorter period to keep recent captures alongside a longer record of connections. For example, keep history for 90 days and captures for 7. Older entries still show destinations, rules, DNS information and traffic totals. Deleting an entry always removes its capture.
- Cleanup runs even while saving is paused. Size and count limits remove temporary activity first, oldest first within each group. A single capture larger than its entire budget is dropped when the connection closes. The entry and other captures remain. Review the effect of a tighter limit before applying it.
- In **Activity settings**, **Clear captured data** removes the packet and application bytes of completed connections. **Clear history** removes all completed events, captures and daily totals. Both leave open connections running. Use **⋮** to delete matching records while keeping aggregate usage intact.

If Luna can’t read the activity settings or open the database, it pauses recording and leaves the files in place. For an unsupported format, **Clear history** also resets activity preferences. Only confirm if you’re ready to discard the saved records.

### Offline databases

Open **Tools → Offline databases** to see installed files, dates and available downloads. With Luna Net running, check **Download through** and tap **Download** or **Update** beside a database. Luna requests the files for that database only. You can leave the page during a transfer and return to see progress or cancel. The current data stays in place until the replacement passes validation.

| Database | Used for | Manual import |
| --- | --- | --- |
| DB-IP Country Lite | Map, flags, destination filters and country rules | Country MMDB |
| DB-IP ASN Lite | Network operator and AS number | ASN MMDB |
| DB-IP City Lite | City, region and coordinates where available | City MMDB |
| Ghostery TrackerDB | Services, categories and organization profiles | [TrackerDB](https://github.com/ghostery/trackerdb) source ZIP |
| DuckDuckGo Tracker Radar | Site prevalence, cookie use and fingerprinting by regional website sample | [Tracker Radar](https://github.com/duckduckgo/tracker-radar) source ZIP |
| MAC vendors | Organization registered for an address prefix | One to four IEEE CSV files |

Use **⋮ → Import file** for local files even when Luna Net is off. IP files can be DB-IP or GeoLite2 in `.mmdb` or `.mmdb.gz` format, up to 256 MiB uncompressed. For a tracker file, use the project's GitHub **Code → Download ZIP** archive. Luna keeps a local index of matching domains and discards the archive. The same menu lets you remove an optional database or restore the included file.

**MAC vendors** downloads the MA-L, MA-M, MA-S and IAB lists together. To install a subset, use **⋮ → Import CSV files** and select all the [IEEE lists](https://standards.ieee.org/products-programs/regauth/) you want in one operation. Each successful import replaces the previous vendor index. **Update** restores all four lists.

For **DuckDuckGo Tracker Radar**, pick one or more regions when downloading or importing. The United States is selected initially. DuckDuckGo publishes all nine website samples in one ZIP. Luna keeps only the selected samples and reuses your selection on **Update**. Tap **Website samples** to remove regions offline or add more by downloading or importing the ZIP again.

Open **About this domain** in Activity or **Tools → Domain & IP lookup → Overview** to see matching reports. Ghostery uses explicit domain entries. DuckDuckGo figures describe a sample of websites, so a match alone cannot establish what a particular app did. [Source and license details](THIRD_PARTY_NOTICES.md#optional-databases) include both tracker publishers’ noncommercial terms.

In **History**, filter by Ghostery service, company or category and Tracker Radar sample, company, category, cookie observations or fingerprinting rating. When you combine Tracker Radar filters, all must match within the same sample. A connection can appear in multiple sample or category groups and counts once in the overall total. Category rules and the **Ads & tracking by app** report use the bundled AdGuard directory.

### Tools and external requests

Tap the star beside a tool to move it to **Favorites** at the top of Tools. Tap the star again to move it back to its group. Favorites stay on this phone across profiles.

**Tools → Record live packets** writes an unencrypted PCAP for all apps using Luna Net. Start Luna Net, open **Record live packets** and choose a file. Use **Stop recording** in Tools or Activity to finish. For a filtered PCAP of retained packets, use **Activity → History → ⋮ → Export activity**.

**Tools → Current network** shows the active Android connection, local addresses, network DNS, interface and routes even when Luna Net is off. It updates while open without sending probes. For a Wi-Fi name and access point ID (BSSID), enable **Wi-Fi name access** under **Settings → Permissions and app lock** and allow precise location. Mobile details can include the carrier, roaming status and signal readings for multiple radios.

**Tools → Subnet calculator** works offline. Enter an IPv4 or IPv6 address with a prefix length, such as `192.0.2.42/27`, or tap the calculator beside an address in **Current network**. You can also use a mask such as `/255.255.255.224`. Enter a second address or subnet to check for overlap. **Convert** switches between address, decimal, hexadecimal and binary forms. **Range to CIDR** gives the smallest set of prefixes covering both endpoints and everything between them.

Open the [Wi-Fi analyzer](#wi-fi-analyzer) or [Cellular analyzer](#cellular-analyzer) from **Tools** or **Current network** to follow signal strength and network changes.

**Tools → Domain & IP lookup → Overview** checks a domain or IP locally, even while Luna Net is off. For a name it uses the bundled directory and addresses already in History. Checking a domain adds no DNS requests. **Open in browser** offers Netify for the displayed public base domain and WhoTracks.Me for selected services. Tapping a link opens the indicated page using the browser’s connection.

**DNS** and **WHOIS** in Tools and inside a record let you check a name or address. **Reload routes and DNS servers** updates local choices. **Run** and **Repeat** send requests through the displayed route.

DNS checks send the question to the selected resolver. WHOIS uses HTTPS [RDAP](https://www.icann.org/rdap) and the IANA directory to contact the registry for the displayed public address or registrable domain. These tools, database downloads and filter list downloads use their selected route outside ordinary per-app rules. The profile’s direct access restriction and global protections covering Luna Net still apply.

### Local services

On Android 13 or newer, open **Tools → Local services**. Choose the Wi-Fi or Ethernet network, select a service such as **SMB file sharing** or **Printers (IPP)** and tap **Browse services**. Use **Custom type** for another DNS-SD service such as `_music._udp`. Android asks for advertisements on that network. A computer with sharing enabled can still be missing if it does not advertise the service.

Tap an advertisement to look up its addresses and port. Check the result against the device you expect. Anyone on the LAN can advertise a name. For a supported private address on the selected subnet, review the suggested device and service before saving. If the address already belongs to a saved device, check the network and add just the service. Port 53 is reserved for DNS. An advertised IP can change, so consider reserving it on your router.

### Wake-on-LAN

Open **Network → Saved devices → your device → Wake device** or choose the device under **Tools → Wake-on-LAN**. Enable Wake-on-LAN on the target computer and enter the MAC address of the adapter that stays powered while it sleeps. Choose one or both paths and tap **Save wake settings**.

- **Local network** uses the device’s saved IPv4 LAN path. Connect to the same private subnet. The path’s selected Wi-Fi names or trusted network still apply. Luna can send a local wake while the VPN is off if the profile and global protections permit it.
- **Tailscale relay** uses a separate, always-on computer on the target’s LAN. Connect Luna to the relay’s Tailscale network and choose the relay computer. For the included helper, select its Tailscale IPv4 address and UDP port 40009. The sleeping device itself does not need Tailscale.

Review **Send through** before sending. When both paths qualify, Luna suggests local delivery on the selected Wi-Fi or trusted network. With an unrestricted local path it suggests the relay. You can change the choice. **Refresh paths** checks availability again. Only the send button transmits a wake packet. Luna sends once on that path and leaves any retry to you. A successful send cannot confirm the target woke up. Check the device or try **Test connection** on a known service after it starts.

#### Set up the optional Linux relay

On an always-on Linux machine with Python 3, a Tailscale interface and a private IPv4 LAN interface that supports broadcasts, run [wake-relay.py](tools/wake-relay.py). For example, replace `eth0` with the LAN interface, `100.64.0.2` with **Luna Net’s own Tailscale IPv4 address** shown under **This phone’s Tailscale IPv4** in Wake settings, and the sample MAC with your sleeping computer’s adapter address.

```sh
python3 tools/wake-relay.py --lan eth0 --phone 100.64.0.2 --mac 02:00:00:00:00:01
```

Keep the helper running. Use `--tailscale` if the Tailscale interface differs from `tailscale0` or `--port` for a different listening port. Restrict access in your tailnet policy to the intended phone and UDP port. No router port forwarding is needed. Each allowed phone can wake every MAC listed on this relay. Repeat `--phone` or `--mac` only for devices you trust. Review the phone address after signing in again or restoring a backup.

The helper accepts only complete wake packets from approved addresses, limits each target to one broadcast every five seconds and sends on UDP 9. It stops on binding errors or if it detects an address change before forwarding. Press Ctrl+C to stop it.

### MAC vendor lookup and port reference

**Tools → MAC vendor lookup** accepts a full MAC or a 6, 7 or 9 digit hexadecimal prefix. Install **MAC vendors** in [Offline databases](#offline-databases) for organization names. The longest match identifies the prefix registrant, which may be the adapter supplier. Randomized or locally assigned addresses cannot reliably identify the manufacturer. The same information appears with Wi-Fi access point addresses and in wake settings.

**Tools → Port reference** searches common assignments and conventions by name, description or exact number. Filter by TCP or UDP. You can also open it for a connection in Activity or for a saved service. A matching port is a clue about what a service might do. Both tools work offline and neither connects to the address or port you enter.

### Website check

Open **Tools → Website check** or use the shortcut in **Domain & IP lookup** or an Activity record’s **DNS and WHOIS** section. Choose the name if you want to check a certificate for that name. Checking an IP asks whether the certificate covers the IP itself. A new check can reach a different server from the original connection.

1. Enter a host or a URL. Luna assumes HTTPS unless you specify `http://`. For a private service, use its IP address, a saved device or a Tailscale name.
2. Check the connection, DNS server if shown and destination. For a saved device, select one access path. Preparing these choices sends nothing. The check uses this path outside ordinary app rules and may start a VPN on demand.
3. Turn on **Certificate only** to stop after the TLS handshake. Otherwise Luna sends a GET for the displayed URL, including the path and query. Remove private tokens before you continue. Luna rejects embedded credentials and drops the fragment after `#`. A plain HTTP request is unencrypted.
4. Start the check. For each redirect, review **Next URL** and any change of host or protocol before choosing **Follow redirect**. You can follow up to ten redirects on the same connection. Open a different private host separately. Use **Redirect chain** to revisit earlier results.

**Certificate chain** shows the certificates the server sent, with issuer, validity in UTC, covered names and SHA-256 fingerprints. A failed verification stops the request. When available, Luna shows the unverified certificates so you can inspect the problem.

**Timing** separates DNS, TCP setup, TLS and reading the body. Time to first byte runs from the start of the check and includes connection setup. Luna tries the first IPv4 address, then the first IPv6 address if TCP could not connect. Each hop has a 25-second limit. A fresh connection, on-demand VPN startup or a different DNS answer can affect the timing.

**Response headers** and **Cookies** describe the server’s reply. Cookie values are hidden and no cookies are sent, even to the next hop. Other headers and URLs can contain private data. Luna discards the body after sampling up to 1 MiB and loads no scripts, images or linked resources. The results describe one HTTP request at a time. A browser using a login, cache or HTTP/3 can behave differently.

### IP and ASN explorer

Open **Tools → IP and ASN explorer** or use the shortcut for an address in **Domain & IP lookup** or **Activity → DNS and WHOIS**. Enter an IP, an autonomous system number such as `AS13335`, or part of an operator name. Choose a matching operator to see its networks. This works offline.

Tap an ASN or operator to explore related ranges. The installed [ASN database](#offline-databases) supplies the prefix and address range. Its boundaries can differ from current routing announcements. Luna lists up to 100 matching names and shows the first 50 prefixes per IP version along with the totals.

**Connections in Activity** shows recorded traffic and the busiest apps, domains and addresses by bytes. DNS queries are excluded. Private addresses can still have Activity even when they have no public owner. Refresh the totals, open the matching connections, view a report or draft a rule for a supported target.

### Test connection

With Luna running, open **Tools → Test connection**. Enter one hostname or IP address, choose the TCP port and select a connection. You can also start from a TCP connection in **Activity** to use its recorded destination IP and port. This makes a fresh check and leaves the original record alone.

- **Hostname** lets you compare IPv4 and IPv6 in parallel or choose one version. Check the resolver shown before starting. Luna looks up the first address of each selected version once per run. For a known Tailscale name it uses that network’s device list.
- **IP address** checks that address on the selected route without looking it up. For private services, enter the IP, a saved device name or its virtual IP. Luna won’t connect to private addresses returned by an external DNS server.
- **Attempts** lets you run once or repeat 5, 10, 20 or 60 times with a one-second pause between rounds. Repeated tests use the same addresses. For a dual-stack comparison, each round can open two connections.

Tap **Start test** or **Test without VPN** to send traffic. A test can start an on-demand VPN and its startup time can affect the first measurement. Luna uses the selected connection outside ordinary app rules, with no automatic fallback. The profile’s direct access restriction, global protections for Luna Net and saved device path requirements still apply. Tap **Stop**, close the results or leave the app to stop. After a network change, reload the choices before starting again.

**Reading the results.** Lookup time and TCP setup time are separate. A port that accepts a TCP connection can still fail during TLS, sign-in or a file transfer. A refusal means a response came back declining the connection. A timeout means setup didn’t finish within five seconds. A missing address or an ineligible route means Luna never attempted TCP for that version.

The TCP ping graph plots successful setup times. Crosses mark failed attempts. The failure rate counts failed TCP connections and cannot tell you how many packets were lost. Jitter is the average absolute change in setup time between consecutive successes. A failure breaks the sequence. Open **Attempt details** for individual results.

### Wi-Fi analyzer

To see nearby networks, turn on Wi-Fi, enable [Wi-Fi name access](#android-permissions) and allow precise location while using Luna Net. Keep Android Location on. You can still follow changes to your active network in **History** without granting access to Wi-Fi names.

Luna starts with Android’s cached readings. **Scan now** asks Android for a new scan. **Auto scan** repeats that request about every 35 seconds and switches off when you leave the tool or put Luna in the background. [Android can limit scans](https://developer.android.com/develop/connectivity/wifi/wifi-scan). Check the age of each reading, especially after moving.

- **Channels** plots signals seen in the last two minutes by channel and width. Tap a signal or its name for details. A reading closer to zero is stronger. Choose a band and open **Channel ranking** to compare common channel choices. Stronger neighbors and wider overlaps count more. The estimate excludes your access point when Android identifies it. It can’t measure airtime use or interference from other equipment. Check which channels your router allows.
- **Nearby** groups radios with the same Wi-Fi name. Expand a group to see individual access point IDs. Open an access point and choose **Compare in History**. Repeat for up to three radios, for example two access points at opposite ends of your home.
- **History** follows the active Wi-Fi signal and plots individual scan readings at the times Android observed them. Tap a signal’s name for timestamped readings. **Network changes** shows handoffs, interruptions and changes to addresses, gateways, DNS and connection status. A gap can mean that no reading was available. The analyzer keeps up to 15 minutes in memory for this visit. **Clear session history** starts a new timeline.

### Cellular analyzer

Open **Tools → Cellular analyzer** to check mobile reception even while Wi-Fi carries your traffic. **Current network** shows which connection Android is using. You can check the data SIM’s carrier, roaming and available signal readings without granting extra permissions. On Android 10, Luna uses the default data SIM.

- **Signal** shows each radio separately. You may see LTE and 5G NR together. A power reading closer to zero dBm means a stronger signal. Quality and signal-to-noise readings help explain why a strong signal can still perform poorly.
- **Cells** shows the serving and neighboring cells Android reports. Check the age of each reading. Luna uses the channel number to calculate a frequency where possible and labels bands it infers.
- **History** plots up to 15 minutes per SIM in memory for this visit. Dotted lines mark observed changes. Serving cell changes need recent cell readings. Leaving the foreground pauses observation and leaves a gap. Closing the analyzer clears the history.
- **SIMs** lets you compare the active SIMs Android makes available. Selecting a SIM here leaves the phone’s mobile data settings unchanged.

Find **Optional access** in the analyzer or under **Settings → Permissions and app lock**. Enable **Cell details** and allow precise location while using the app to see cells. Keep Android Location on. Enable **SIM details** and allow Phone access to see other active SIMs. You can enable either option independently. Losing access to cells or SIM details clears the session history for all SIMs.

#### Comparing cellular readings

**Signal** checks about every three seconds. **Cells** asks for updates about every 15 seconds. Android can return older measurements on either tab. Compare the same SIM, radio, measurement and age. Luna gives identical readings the same rating on both tabs. The separate **Android rating** can differ because [Android can use carrier-specific criteria](https://source.android.com/docs/core/connect/signal-strength).

Luna uses these fixed reference ranges, adapted from [Teltonika’s mobile signal guide](https://wiki.teltonika-networks.com/view/Mobile_Signal_Strength_Recommendations). Each number is the minimum for that rating. Lower readings are **Poor**. The ranges are approximate, especially for older radios. They don’t predict download speeds.

| Measurement | Fair | Good | Excellent |
| --- | ---: | ---: | ---: |
| LTE and 5G power (RSRP or SS-RSRP) | −100 dBm | −90 dBm | −80 dBm |
| Quality (RSRQ or SS-RSRQ) | −19 dB | −15 dB | −10 dB |
| Signal to noise (RSSNR or SS-SINR) | 1 dB | 13 dB | 20 dB |
| 2G and 3G power | −100 dBm | −85 dBm | −70 dBm |

For example, **−86 dBm** is good LTE power, while **0 dB** is a poor signal-to-noise ratio. LTE RSSI includes interference, so Luna leaves it ungraded and never substitutes it for missing RSRP.

### Compare DNS servers

Open **Tools → Compare DNS servers**, or use the shortcut in **Network → DNS** or a DNS lookup. **Past performance** uses recorded Activity and works with Luna stopped. It groups attempts by server, protocol and route. Expand a row for replies, timeouts, backup use, interruptions and answers blocked by Luna. Average times include connection setup and valid DNS error replies. They exclude other attempts and local bandwidth waits. Refresh to include new activity. Only attempts recorded with server timing contribute to the averages.

To compare live answers, start Luna Net, enter a name and select a record type, or enter an IP for a reverse lookup. Choose **Add DNS server** for each of two to four server and route combinations. A custom server here applies only to this comparison. Review the list, then tap **Compare answers**. Each selected resolver receives the question through the displayed connection. A selected VPN can start on demand. There is no automatic fallback or unselected comparison.

Expand a result for records and lifetimes. Luna compares complete answers without relying on record order or TTL. A timeout or partial reply can leave the comparison incomplete. Different answers can be legitimate, for example when a service sends nearby users to different servers. The comparison does not change DNS settings, populate the DNS cache or add events to Activity.

**Checks** defaults to **Once**. Choose 5, 10 or 20 checks, choose the pause between rounds and tap **Track changes**. The pause starts after every selected resolver has been checked. Keep the tool in the foreground. Stopping the run, closing the results or leaving the app ends the checks.

In **DNS timeline**, matching numbers mean matching answers for that record type. An asterisk marks a change since the last complete reply from that server. Select a round to inspect its records. IPv4 and IPv6 are compared separately. The countdown uses the shortest returned record lifetime (TTL) from the time Luna received the reply. An expired countdown does not tell you when a particular cache will refresh. Agreement only describes the servers and times you checked.

### Check public IP

Open **Tools → Check public IP** with Luna running. Choose one route, select the checks and tap **Run checks**. Opening the tool reads local settings only. Each run uses the selected route without a backup.

| Check | What leaves the phone |
| --- | --- |
| HTTPS · TCP | Separate IPv4 and IPv6 requests to Cloudflare’s [trace service](https://developers.cloudflare.com/privacy-proxy/get-started/) at `1.1.1.1` and `2606:4700:4700::1111`. Cloudflare sees the public IP. |
| UDP | The chosen resolver looks up `stun.cloudflare.com`. [Cloudflare STUN](https://developers.cloudflare.com/realtime/turn/) sees the source IP and port on UDP 3478. |
| Identify DNS resolver | The chosen resolver receives a TXT question for `whoami.ds.akahelp.net`. [Akamai](https://www.akamai.com/blog/developers/introducing-new-whoami-tool-dns-resolver-information) sees the resolver that forwards the question and may receive a client subnet. |
| Custom website | A public HTTPS URL replaces the default checks. Its server sees the request and must return the public IP as plain text. A hostname also needs DNS on the selected route. |

Enter known IPs under **Expected addresses** for a local comparison. To compare against your regular connection, select regular internet separately and tap **Check without VPN**. This deliberately exposes your regular public IP to the chosen check service. Use the same endpoint before changing networks or settings.

An unexpected address deserves investigation. Providers can rotate exit addresses, and unrelated routes can share a DNS resolver. An inconclusive result means Luna couldn’t establish what the service saw. These checks cover the chosen route. For an individual app, also review its rules, DNS and Activity.

## Appearance and app information

Under **Settings → Appearance**, follow the phone theme or choose light, dark or custom. Pick an accent or set the background, cards, accent and text separately. Luna adjusts contrast for readability. Set interface size from 70% to 160% with the slider, a percentage or a pinch on the preview.

In landscape, the main tabs move to the side. When there’s enough room, Home shows the mode beside the connection status, Network shows saved servers beside your defaults, and Activity places connection details beside the summary. Packet and byte viewers use the full page width.

**Settings → About** shows the version and build. Open **Open source licenses** to search bundled notices and read the app license offline.

## Configuration history

Open **Settings → Configuration history** to save a working setup before experimenting with routes, DNS or the firewall.

1. Tap **Save snapshot**, give it a name and optionally add a description. A named snapshot stays on this device until you delete it.
2. Tap a snapshot to compare it with the **Current setup**. The snapshot is the **After** side. Choose a different version under **Before** to compare two saved versions. Choose **Compare with current** to return to restoration.
3. Tap a change to see both values. For example, open a rule to check its priority, the VPN it uses and what happens when that VPN is unavailable. Search larger comparisons by name, app, address or setting.
4. Use **Preview traffic** to evaluate both setups against retained History. You can choose profiles, change the time period, [simulate failures](#simulate-failures) and inspect the events behind each count. Both versions use your current global protections. Incomplete observations, including unfamiliar Tailscale routes, can give an **Unknown** result.
5. Choose **Restore setup** to review the whole network, or open a profile, rule or shared group and choose its restore action. If you added an item after saving the snapshot, the corresponding action removes it. The review shows the actual changes, dependencies and any warnings. You can preview traffic again for just this selection. Choose **Apply changes**, then **Restore** to confirm.

A full snapshot includes trusted networks and automations. Restoring a single profile or rule leaves the current trusted network checks and automations in place. Traffic previews evaluate the chosen profiles without replaying app launches or automation timers.

For example, if a new rule broke a service, open the older snapshot, tap the rule and choose **Restore rule**. This also restores its priority relative to the other rules where possible. Your other edits stay in place. A missing VPN or required group can prevent a partial restore. Restore the dependency first or review the entire setup.

### Undo and retention

**Undo last restore** opens the setup saved immediately before the last restore. Review it like any other snapshot. A full restore also replaces any edits made since that point. Each successful restore replaces the previous undo copy, even when automatic saving is off. Use the bookmark icon on an automatic or undo copy to keep it under a permanent name.

**Automatic snapshots** is off by default. Turn on **Save before changes** and choose how many copies to keep, from 1 to 100. Changes to profiles, trusted networks, automations, VPNs, DNS, firewall policies, list contents and shared groups can create copies. Opening a VPN, changing a favorite, observing an app or editing the appearance alone does not. Turning the option off keeps the existing copies. Use the trash icon beside an entry or **Manage storage** to remove snapshots without changing the active setup.

Snapshots are encrypted locally. They include WireGuard private keys and filter lists. **Removing a VPN leaves its saved copies intact.** Snapshots exclude Tailscale sign-ins, device permissions, app lock, traffic history, bookmarks, saved Activity views and ongoing observation windows. If a restored profile removes a group used by a saved view, the view keeps its current apps as a fixed selection. Undo does not relink it.

A full restore can remove Tailscale sign-ins. Restoring a removed network creates a signed-out entry with no exit node selected. Sign in and enable it again. Changed filter subscriptions may need automatic updates turned back on. A running VPN applies restored policies immediately, so connections may be interrupted. For a copy you can take to another phone, use [Export and import](#privacy-and-storage).

## Privacy and storage

Settings, rules, credentials, Tailscale state and retained activity use app-private storage with Android Keystore protection. Android backup and device transfer are disabled. Temporary capture data can be encrypted on disk with a key held only in memory. Tailnet Lock can store public trust records in the tailnet’s private directory.

In **Settings → Permissions and app lock**, turn on **Require screen lock** to protect Luna Net with your phone’s screen lock. **App lock timeout** defaults to **Immediately**. Choose a preset or set hours, minutes and seconds to allow quick returns. Only time away from the app counts. If Android closes the app process, the next launch requires an unlock. The VPN service keeps running with access to its keys while the app is locked. **Block screenshots** is a separate option, off by default.

Switching apps keeps your place, including when you need to unlock Luna Net on return. If Android has ended the process, restoring the task brings back only the main tabs you visited. Searches, drafts and open records stay in memory.

Under **Settings → Export and import**, choose **Export settings** to save a password-protected file. Select profiles, individual VPNs, saved devices, global protections, Activity views, theme colors or interface size. A profile includes its rules, filter lists and the connections it uses. You can also select a chain by name. Each selected chain includes all its underlying WireGuard configurations. Selecting just an individual server exports only that server. A view includes its search, filters and alert settings. Imported views are added as copies with alerts off. The file includes the selected WireGuard private keys. Keep the password and original configurations safe.

A selection includes the trusted networks it needs. The full network setup includes automations. An **Unrecognized Wi-Fi** action depends on every trusted network, so the full export includes them all. Imports merge trusted networks. Review the resulting list if you use that action. A conflicting name or different checks for the same identity stop the import.

A saved device includes its services, ordered paths, Wi-Fi name restrictions and associated VPN configurations when available. Review the selection before export. Importing an identical device preserves its original network bindings. A conflicting device name, hostname, virtual address or retired address stops the import. Replacing the network setup or restoring a configuration snapshot keeps the phone’s saved devices. If their original network is removed, edit the devices to choose a new route.

Imported global protections apply alongside existing ones, even when replacing the network setup. Selecting a protection includes its required VPN when available. A local protection that needs a removed VPN stays in effect. Review it under **Rules → Firewall → Global protections** before allowing a replacement.

Profiles include their groups, schedules, data budgets and VPNs referenced by status conditions. Copies, settings exports and configuration snapshots include budget definitions and rule thresholds. Usage counters stay with the original profile on this device. Transfer an Activity view together with its group’s profile to keep the link. If you transfer the view alone, it keeps the current list of apps. Replacing profiles also preserves existing views as fixed lists when their groups are removed.

**Import settings** opens a review before making changes. A backup must identify which sections it contains. If that list is missing, use a version that can read the file to export a new copy.

Stop Luna Net to import network settings. By default, Luna adds copies, leaves your active profile selected and clears automatic triggers on the copies. To restore saved automation and replace all existing profiles, VPNs and Tailscale sign-ins, select the complete network setup and confirm **Replace network setup**. Imported list updates start off and imported tailnets need a new sign-in.

Activity records, bookmarks, investigations, alert history, capture and retention preferences, downloaded databases, permissions, app lock and screenshot settings stay on the device. **Traffic exports are unencrypted** and remain in the destination you chose, including any cloud-backed folder.

Luna Net excludes its own package from the VPN to reach tunnel endpoints. Endpoint hostnames use system DNS. Tailscale needs network access for sign-in, coordination, NAT traversal and relays. No analytics or diagnostic uploads are configured.

### Android permissions

Android’s VPN permission lets Luna Net filter and forward traffic. The foreground service keeps the connection running. Internet, network state and Wi-Fi state access let it reach servers and react to network changes. Luna Net uses the list of installed apps to identify traffic, display app names and icons and let you pick apps for rules.

| Optional access | What it enables |
| --- | --- |
| Notifications | Connection status and speeds, firewall prompts, Activity alerts and data budget warnings |
| Nearby devices on Android 17 and later | Direct access to local devices and LAN DNS servers |
| Precise location | Wi-Fi names, access points, scans and matching, or serving and neighboring cells in the [Cellular analyzer](#cellular-analyzer) |
| Phone | Details for active SIMs in the Cellular analyzer |
| Background location | Wi-Fi name matching for rules, profiles and saved devices while other apps are open |
| Usage access | Foreground and background estimates for app rules and Activity |

Manage optional access in **Settings → Permissions and app lock**. Use **Open Android app settings** there to review permissions and notifications.

**Wi-Fi name access.** Turn on Android Location, enable **Wi-Fi name access** and allow precise location. To keep matching Wi-Fi names while using other apps, tap **Wi-Fi names in the background**, then choose **Permissions → Location → Allow all the time**. With only while-in-use access, Android can hide the name as soon as you switch apps. Luna uses this permission to read Wi-Fi information and never requests your geographic coordinates. Turning off name access in Luna stops matching names. You can revoke the Android permission separately.

### Android limits

- The engine forwards IPv4 and IPv6 TCP and UDP with a 512-flow limit. It does not provide inbound listening, multicast discovery or arbitrary interface capture. Android may be unable to attribute shared UIDs or system lookups. Wi-Fi names require location access. Foreground estimates require optional usage access.
- WireGuard imports require client addresses, a private key, peer public key, endpoint and allowed routes. Shell hooks and unsupported directives are rejected. The batch limit is 500 entries, 128 KiB per configuration and 8 MB expanded.
- Stopping Luna Net stops its firewall and monitoring. Protection during an update, crash or reboot depends on [Android’s VPN settings](PROTECTIONS.md#startup-updates-and-interruptions).
