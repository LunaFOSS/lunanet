# Working on Luna Net

Start with [README.md](README.md) for setup, [the guide](GUIDE.md) for user workflows, [PROTECTIONS.md](PROTECTIONS.md) for traffic guarantees and limits, [CONTRIBUTING.md](CONTRIBUTING.md) for commands and [DEVICE_TESTS.md](DEVICE_TESTS.md) for behavior that needs a phone. Preserve the current interface, supported Android versions and privacy defaults during maintenance.

## Design for the full capability

**Build features so users can combine them freely wherever they make sense.** Treat each request or bug report as one example of a broader expectation. Identify what the user needs to control, which choices depend on it, and where the app must act to keep all those choices available. If the current design rules out a valid combination, revisit the design.

For example, a report that a website escaped a block raises a broader question. Can users apply any rule to a website Luna can identify? Learning the name after connecting may let Luna stop the transfer, but the opportunity to choose a VPN has already passed. Make the name available to the shared rule engine while it can still select a VPN, use Tailscale, go direct, block traffic or apply an exception.

Test the reported case and representative combinations that require different decisions. Limit support only when a concrete constraint makes broader behavior infeasible. Document the constraint, the affected cases and what users can expect instead.

## Boundaries

- A request must serve traffic the user chose to forward, a connection they started, an explicit tool action or an enabled subscription. No startup probes, telemetry, crash uploads or network logging services. Keep the Tailscale feature exclusions in `engine/tags` on every production target.
- Keep keys, node state, authentication links, package names, IPs, DNS names and packet contents out of diagnostic logs, exception text, saved UI state and test fixtures derived from real activity. Users can inspect sensitive payloads locally. Only a deliberate export sends them to a document provider.
- Use Android 10 (API 29) as the lower bound. Preserve runtime permission checks and OS-specific behavior. Avoid migrations, readers and defaults that serve only obsolete app formats. Reject unsupported formats without writing over the originals. Deleting user data requires a separate, confirmed action.
- Keep ordinary choices accessible without onboarding. Match the shared Compose controls, use short labels and show the actual effect of a route. Use content descriptions and tooltips on icon-only actions. Test narrow widths, large fonts and both themes when relevant.
- Comments and documentation describe **how the app works now**. Explain only non-obvious constraints, format details, threading or the reason a simpler-looking approach would fail. Avoid change histories, comparisons with previous implementations, removed-feature descriptions, task notes and comments that repeat names. Keep a single current explanation of each behavior. Use commit history and release notes for change history.

## Code and documentation

- Use Kotlin conventions, Compose state ownership and Go formatting. Prefer small functions and existing types. Keep UI state separate from durable settings, and leave policy decisions in the shared engine. Remove unused resources, dependencies and test scaffolding from shipped code.
- Preserve supported Android API behavior. Add a compatibility path for an app format only when a supported install or export needs it. Document the affected format and cover the specific risk of data loss.
- Update the user guide alongside changed interactions. Describe protection boundaries, unavailable observations, failure behavior and destination of external requests in the relevant section of PROTECTIONS.md. Keep installation and build commands in the README. Use invented examples and screenshots with synthetic data under `.github/images/`.
- Treat contributions as GPL-3.0-only. Review new libraries, embedded datasets, generated files and native feature changes for licensing, attribution, privacy and size. Keep [the inventory](THIRD_PARTY_NOTICES.md) and About in sync.

## Ownership

Android code is in [com.lunanet.app](app/src/main/java/com/lunanet/app). Keep small, focused collaborators in the existing package. The Go module lives in [engine](engine).

| Area | Entry points and responsibilities |
| --- | --- |
| UI and navigation | `MainActivity` owns unlock and window privacy. `Documents` holds pending picker results in memory. `NetNavigation` manages tab visits and Android entry points. `NetScreen` coordinates server and mode changes. `PageLayout` owns pages, sheets and retained visits. `Components`, `Dialogs` and `Scrollbars` provide shared controls. |
| Settings | `Model` defines the JSON document helpers. `ProfileModel`, `Plan`, `Modes` and the folder models transform settings. `NetApplication.save` persists edits. `SettingsValidation` checks edits and restores. `ProfileTargets` finds and remaps connection references. `Vault` protects local material. `TailnetIdentities` manages node state and pending deletions. `TailnetSignIn` owns offline registration and releases the engine before service start. `SettingsTransfer` handles backup policy. |
| Network recognition and automation | `TrustedNetworks` checks Wi-Fi observations and `trusted.go` matches verdicts. `AutomationSession` owns timers, priority and temporary actions. Edit the saved profile and use the `AppliedPolicy` snapshot for status and diagnostics. |
| Configuration history | `SnapshotStore` serializes encrypted checkpoints with settings writes. `SnapshotChanges` compares policies, `SnapshotRestore` checks references and prepares a selected restore. Apply only the reviewed settings object and keep device access controls and Tailscale identities outside snapshots. |
| Rule editing | `RuleTargets` edits match criteria and `RuleRouting` edits routes and DNS. `RuleModel` validates drafts. `RuleSummary` generates names and previews. `RuleSaving` provides the policy review and save controls. |
| Android networking | `NetService` owns the VPN descriptor, foreground notification, poll loop and shutdown. `NetworkEnvironment` supplies the underlying network snapshot. `AppActivity` resolves socket ownership and optional app state. `UpdateRecovery` and `NetTileService` handle entry points outside the main activity. |
| Native boundary | `Native.kt`, `bridge.c`, `bridge.go` and `control.go` exchange JSON commands, raw chunks and file descriptors. Keep JNI names aligned with `app/proguard-rules.pro`. `poll.go` collects events and link health. `trace.go` evaluates policy previews. The host test build uses the same boundary. |
| Native forwarding | `flow/` handles the TUN and TCP/UDP relay. `manager.go` owns router lifetime. `links.go` prepares clients from `wg/` and `tailnet/`. `demand.go` manages WireGuard startup, socket use and idle shutdown. `wire_chain.go` validates hop dependencies and pins inner sockets and endpoint lookups to the preceding tunnel. Keep chain IDs separate from source VPN IDs. Hops enter standalone routes and pools only when enabled separately. Include all sources in transfers and compare the full path before reusing a saved approval. `policy.go`, `destinations.go`, `routing.go`, `tail_routes.go` and `dial.go` evaluate and apply policy. `quality.go` aggregates passive WireGuard samples. `selection.go` ranks eligible provider and folder routes. `balancing.go` schedules new choices and `assignments.go` tracks reuse and rotation. Keep per-rule choices isolated from the profile and pool defaults. |
| Saved devices | `SavedDeviceModel` allocates virtual addresses across profiles. `DeviceTransfer` checks imported bindings. `devices.go` enforces route ownership. `device_paths.go` evaluates each endpoint for live traffic, tests and historical previews. `NetworkEnvironment` rechecks Wi-Fi paths and binds their sockets before connect. |
| Shared criteria | `SharedGroup` owns profile groups and schedules. `groups.go` compiles them for rules and approvals. `ActivityAppGroup` resolves app membership for saved views and alerts. `StateConditions` and `state_conditions.go` handle app, device, network and VPN readings. |
| DNS and tools | `dns.go` handles intercepted DNS. `dns_routes.go` selects eligible routes and resolvers. `dns_transport.go` carries plain, TLS, HTTPS and QUIC questions on the selected socket. `DnsCacheScreen` inspects live associations and `ResolverComparison` separates recorded performance from explicit queries. `dns_chain.go` follows the question through the answer section. `dns_protection.go` checks replies before `dns_cache.go` saves associations. Keep the live checks, rule tester and History previews aligned. `local_dns.go` validates local answers and reserves their names across app and network changes. `lookup.go`, `registration.go` and `fetch.go` perform user-requested checks and list downloads. |
| Investigation | `ActivityLinks` checks recorded DNS evidence and possible links. `Investigations` owns bookmarks, annotations and collection membership. `InvestigationStore` copies captures in pages under a separate key. Keep each detail reader and export scoped to its `ActivityRecords` source. |
| Bandwidth | `BandwidthModel` and `BandwidthEditor` use whole bytes per second. `bandwidth.go` resolves limits against the actual route. `rate_scheduler.go` shares allowances and prioritizes apps separately for each direction. |
| Data budgets | `BudgetModel` validates scopes and resets. `BudgetUsage` checkpoints totals outside History. `traffic_rules.go` compiles traffic conditions, `traffic_meter.go` tracks active profile usage, `traffic_checkpoint.go` loads and drains usage snapshots and `budget_limits.go` enforces allowances across streams, datagrams and DNS. |
| Activity | `events.go`, `packets.go` and the native capture writers feed `History`. `HistoryBook` owns accounting and cleanup. `HistoryStore` encrypts SQLite rows and chunks. `HistoryCodec`, `Capture` and `PacketFile` handle representation and export. `HistoryDecision` explains recorded outcomes. `HistoryQuery` matches records, `ActivityResults` loads results, `ActivitySearch` reuses compatible matches and `HistoryNavigation` tracks visits. |
| Saved views | `SavedActivityView` stores queries in settings. `ActivityViewStats` charts matching results. `ActivityAlerts` feeds event updates to `AlertEvaluator` on a separate worker. `AlertNotices` links to retained events using opaque tokens. |
| Network reports | `NetworkReports` and `SubjectReport` open metadata snapshots from Activity. `ActivityReport` derives totals and evidence. `BehaviorComparisonModel` and `RecurringTraffic` analyze those records. `ReportRecords` connects findings to event details, alert filters and rule drafts. |
| Protection | `ProtectionAuditModel` inventories profile settings. `ProtectionReports` uses `RouteEvidence` for recorded traffic and DNS. `ConnectionTimelineModel` derives changes and protection periods from retained observations. `RuleRevisions` tracks installed rule changes within a service session. |
| Global protections and checks | `GlobalProtections` edits installation-wide restrictions. `protections.go` checks actual routes and DNS servers. `simulation.go` models failures for rule tests and replay. Only explicit checks in `ConnectivityCheck` use `connectivity.go` to contact external services. |
| Capture files | `CaptureWorkspace` owns open documents and cancellation. `CaptureReader` streams frames to `OfflineFlows` and encrypted, unlinked pages in `OfflineCapture`. Keep names, links and packet IDs local to one file. Compare summaries in `CaptureComparisonModel` without sending imported records to History or the network. |
| Packet inspection | `PacketInfo` and `PacketFields` decode a selected capture. Field offsets are relative to the IP packet. `TcpAnalysis` scans saved pages on demand and keeps bounded packet references for `PacketInspector`. `TcpStream` reassembles bounded pages. `CaptureSearchModel` scans application data and `TlsInspection` reads visible handshakes. |
| Interactive firewall | `access.go` matches saved permissions. `approvals.go` owns the waiting queue, deadlines and temporary decisions. `approval_flow.go` checks live requests before forwarding. `InteractiveFirewall` connects the service to `FirewallInbox` and `FirewallNotices`. `FirewallLearningModel` derives proposals from retained Activity. |

## Settings and lifecycle

Treat published `Doc` objects as immutable. `change` is a shallow copy. Reference equality protects against stale edits and detects changed policies. Snapshot form values before queuing a save. Apply the edit to the latest document on the settings worker, validate before writing, then publish. Never dismiss another editor from a late callback.

- The settings and native control dispatchers each serialize their own work. Keep blocking reads, imports, parsing and writes off the main thread. Preserve coroutine cancellation. Cancel or invalidate stale results when an editor closes, the active profile changes or a network epoch expires.
- Android uses one VPN interface. The app package stays excluded so tunnel transports do not recurse. Never interpret the VPN’s own routes as proof that a LAN address is reachable. An unknown Android route set differs from a known empty set.
- The Go router prepares a configuration before replacing the active one. Preserve independent clients and recheck flows on changes. Keep blocking network calls and client teardown outside the router lock. A descriptor has exactly one owner, including on errors.
- Cancel and join the service poll before stopping native clients. Drain the final event pages before ending the history session. Always make the notification, tile and status panel agree with the service phase. A stop or revoked permission must disarm update recovery.
- Keep one identity and state directory per tailnet. Finish offline registration before using the live engine. Delete a retired identity only after its client closes and the committed library no longer refers to it. Late callbacks must not recreate keys. Restoring a backup assigns fresh identities, disables subscriptions and preserves the receiving device’s lock and screenshot policy.

## Routing and recording

- Keep route evaluation in the engine. Use its parser for editor validation and its decision path for **Test a rule**. Evaluate all applicable rules in priority order until a scoped stop. Blocks win, and competing route and DNS choices use priority independently. Folder changes must preserve global rule priority. Only a deliberate VPN folder rename retargets group policies.
- Scope group references to their profile. Preserve rule order and refresh dependent decisions, views and alerts when membership changes. Distinguish unavailable state from a negative reading in live decisions and simulations. History previews must use evidence from the event itself.
- Hold unfamiliar traffic before forwarding and release router locks before waiting. A reply must belong to the original request. Keep the deadline in the engine, recheck policy before opening a route, and leave unrelated traffic running. Observing an app must respect History retention and leave the active policy untouched.
- Explicit policy takes precedence over automatic Tailscale selection. Ambiguous private routes must stay blocked until resolved. Keep fallback inside the selected scope. Direct access requires an explicit choice, including for DNS. Never replay an unanswered UDP datagram down another path.
- Attach the current global protections at the engine boundary for every profile and preview. Preserve them across restores. Test constraints against concrete servers, DNS paths, backups, approvals and live rechecks. Keep simulations local and never run an unrequested direct comparison.
- Use observed DNS responses without additional lookups. An ambiguous association may label History with an inference marker. It must never decide where traffic goes. Evaluate visible names from the initial TLS, HTTP or QUIC message through the shared policy before opening an upstream route. Keep later observations confined to Activity.
- Recording and retention are separate. The capture limit applies per direction to each new flow. Temporary activity can use encrypted disk space, but its key stays in memory. A pause must never promote a temporary flow or erase saved activity. Keep cleanup, per-record deletion and clearing distinct.
- Use the same Activity query for interactive filters, statistics and alerts. Keep alert evaluation off the history dispatcher. Preserve an alert on disk only when its source event is saved. Never persist comparison totals that could reveal paused activity.
- A bookmark is an explicit snapshot. Keep it independent from the live recorder, session keys and cleanup. Restrict group exports to the selected investigation. A failed copy must leave no partial records.
- Serialize history mutations and drain native pages in order. Keep live writes above the startup ID boundary. Restore the usage index and encrypted activity in pages before building full-history alert baselines or applying global retention limits. The native chunk writer must not wait on the history dispatcher, which can already be waiting for a poll. Preserve bounded reads and pagination for large captures. A failed export must never report success.
- Back dismisses the innermost control before navigating. Preserve search, expanded sections and list position per visit. Keep passwords and payloads out of Bundles. Screenshot blocking and device authentication are independent.

## Verification

Run one Gradle invocation at a time per working directory. Use the wrapper with the [documented toolchain](README.md#build-and-verify).

```sh
./gradlew :app:testDebugUnitTest --tests '*RuleScreenTest'
bash .github/scripts/check-engine.sh
./gradlew :check :app:assembleDebug :app:assembleRelease -PsignReleaseWithDebugKey=false
python3 tools/notices.py --check --apk app/build/outputs/apk/release/app-release-unsigned.apk
bash .github/scripts/release-apk.sh check app/build/outputs/apk/release app/build/outputs/mapping/release/mapping.txt
bash .github/scripts/test-ci.sh
```

- Choose the lowest layer that can reproduce the behavior. Test realistic failure modes, scope and cancellation. A test must protect a user outcome or contract. Avoid source-text checks, trivial getters, constants, duplicated assertions and tests whose sole purpose is to produce media. Keep preview rendering [opt-in](CONTRIBUTING.md#android).
- Use synthetic traffic, loopback peers and disposable test credentials. The engine check runs vet and race tests with production exclusions and one [subnet test](CONTRIBUTING.md#native-engine) with advertising enabled. Keep this exception confined to the test peer.
- Distinguish host coverage from [device validation](DEVICE_TESTS.md). Check a signed, optimized build on Android for VPN lifecycle, lockdown, update recovery, network changes, route isolation, exports and OS permissions. Report skipped cases.

## Release boundaries

- Follow [release signing](CONTRIBUTING.md#release-signing). Keep `com.lunanet.app`, increment the Android version code and match the version name to the tag without its leading `v`. Keep R8, resource shrinking, JNI exports, the two supported ABIs and 16 KiB alignment working. Verify the APK and mapping together.
- Leave ordinary release builds unsigned. Never give signing credentials to Gradle, test workers or pull request jobs. A private optimized preview may explicitly opt into `-PsignReleaseWithDebugKey=true`. Never distribute it as a release. Preserve personal builds and their matching mappings when verifying in a shared workspace.
- Keep actions pinned to reviewed commits. Run `actionlint` and the CI script tests when workflows change. Sign only a verified artifact of the exact tagged source in the upstream repository. Keep credentials outside the project and limit them to signing. Reject moved tags and existing drafts. Publication is manual.
- Do not generate or access release keys, modify secrets, push tags, change repository visibility or publish without explicit maintainer authorization.
