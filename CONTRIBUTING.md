# Contributing to Luna Net

Follow the [build instructions](README.md#build-and-verify) and read [AGENTS.md](AGENTS.md) for the ownership and privacy constraints of the affected code.

For a routing problem, include Android version, device type, network type, mode, a minimal rule order, the expected path and the recorded decision. Use invented names and documentation addresses such as `192.0.2.17` and `service.example`. Never attach a real WireGuard configuration, Tailscale login URL, encrypted backup, private network map or raw traffic export. Check screenshots for personal details.

## Making changes

- Keep Android permissions, lifecycle, protected storage and UI in Kotlin. Keep packet forwarding, policy evaluation and provider clients in Go. Update both sides and the host bridge tests for a JNI contract change.
- Follow Kotlin conventions and `gofmt`. Prefer direct, focused code. Keep comments about current behavior and constraints. Document the user-visible outcome close to the relevant instructions.
- Test behavior with synthetic data. Choose a small regression that demonstrates the failure. Avoid relying on exact wording unless the label is essential to a user interaction.
- Keep network access purpose-specific and routes explicit. A failed tunnel, ambiguous private route or unresolved DNS server must never create an unrequested direct connection.
- For new dependencies, review Android support, size, background network behavior and license terms. Refresh [packaged notices](THIRD_PARTY_NOTICES.md#updating-the-inventory) as needed.

## Android

```sh
./gradlew :app:testDebugUnitTest --tests '*RuleScreenTest'
./gradlew :check :app:assembleDebug :app:assembleRelease -PsignReleaseWithDebugKey=false
python3 tools/notices.py --check --apk app/build/outputs/apk/release/app-release-unsigned.apk
```

The root check runs source hygiene, JVM tests and release lint. Robolectric tests load a host build of the native engine. Tests that load JNI share the SDK and graphics configuration used by `BridgeTest`, since a native library can be loaded by only one sandbox class loader in the process.

Screen previews are optional. For example, this command writes rule editor examples under `app/build/previews/`.

```sh
./gradlew :app:testDebugUnitTest --tests '*RuleScreenTest' -Ppreviews=true
```

## Native engine

Use the Android feature tags for host tests. Test peers and the local Tailscale control server require loopback sockets.

```sh
cd engine
gofmt -l .
go vet -tags "$(cat tags)" ./...
go test -race -tags "$(cat tags)" ./...
go test -race -tags "$(sed 's/ts_omit_advertiseroutes,//' tags)" -run TestTailnetLocalRegistration ./tailnet
```

The last command lets the local test peer advertise a subnet. Keep that feature excluded from the Android client.

The race suite exercises simultaneous local WireGuard peers and two independent Tailscale control servers with overlapping identities. Synthetic tests cover map changes during a dial or DNS reply, account storage failures and randomized routing decisions. Android host tests exercise interface replacement and encrypted state through JNI. For changes to routing, capture or networking, check relevant scenarios on a [physical device](DEVICE_TESTS.md) and describe what remains untested.

## Optional Wake-on-LAN relay

On Linux, run `python3 -B tools/test_wake_relay.py -v` when changing the [relay](tools/wake-relay.py) or its packet format. These tests simulate interface changes, sender approval, target approval and repeated requests without contacting a real device. [On-device checks](DEVICE_TESTS.md) cover delivery to a sleeping computer.

## Before opening a pull request

Explain the user-visible result, the checks you ran and any device-specific behavior you could not verify. Include synthetic examples for routing and filtering changes. Review [the guide](GUIDE.md) and [traffic protections](PROTECTIONS.md) for affected instructions. Contributions to Luna Net are distributed under [GPL-3.0-only](LICENSE).

[Build and test](.github/workflows/ci.yml) verifies pushes and pull requests with read-only access. Run `bash .github/scripts/check-engine.sh` for the complete native checks above, including dependency verification. Follow the [build and verification steps](README.md#build-and-verify) to check both Android variants, packaged licenses, native libraries, APK alignment and R8 mapping. For changes to Actions, run `actionlint` and `bash .github/scripts/test-ci.sh`.

## Release signing

Builds and tests need no distribution credentials. The release input is `app/build/outputs/apk/release/app-release-unsigned.apk`. Keep `app/build/outputs/mapping/release/mapping.txt` from that exact build.

### Local signing

In a trusted checkout with the [build tools](README.md#build-and-verify) on your path, run `./build-release.sh`. It checks the engine and Android variants, validates the unsigned package, then signs and verifies it with Android Build Tools. A successful run replaces `app/build/outputs/apk/release/app-release.apk`. Archive the APK and mapping together before rebuilding.

The default is `~/LunaSigning/lunanet/release.jks` with alias `lunanet`. To use another location or alias, run `./build-release.sh /path/to/release.jks alias` or set `LUNA_KEYSTORE_FILE` and `LUNA_KEY_ALIAS`. The helper prompts privately for passwords. It also accepts `LUNA_KEYSTORE_PASSWORD` and `LUNA_KEY_PASSWORD` from a secure environment and removes them from the build environment. Keep credentials out of shell history, Gradle properties and project files. Set `LUNA_CERT_SHA256` to check the signer against a previously recorded public certificate fingerprint.

### Maintainer setup

1. Enable Actions for `LunaFOSS/lunanet` and allow the pinned actions. Restrict release tags and changes to trusted branches, workflows and signing helpers. Verification needs read access. The draft job needs Actions read and Contents write.
2. Use a dedicated Luna Net key. The Luna maintainer can run `~/LunaSigning/setup-signing.sh` outside the checkout with app name `Luna Net` and repository name `lunanet`. Keep a secure backup of the keystore, alias and passwords. Record the public certificate SHA-256 separately and keep the same [signing identity](https://developer.android.com/studio/publish/app-signing) for future updates.
3. Configure the following repository secrets through the setup helper or GitHub Actions settings. Set the repository **variable** `LUNA_CERT_SHA256` to the independently recorded fingerprint. This catches a different key with the same alias. The workflow requires it for custom aliases.

| Repository secret | Value |
| --- | --- |
| `LUNA_KEYSTORE_BASE64` | Base64 encoding of the dedicated JKS file |
| `LUNA_KEYSTORE_PASSWORD` | Keystore password |
| `LUNA_KEY_ALIAS` | Key alias, normally `lunanet` |
| `LUNA_KEY_PASSWORD` | Private key password |

### Draft and publication

1. Set `versionName` and increment `versionCode` in [app/build.gradle.kts](app/build.gradle.kts). Review the diff, dependencies, notices, checks and [device results](DEVICE_TESTS.md). Confirm the source archive includes the build inputs and attribution files.
2. Push a new `v<versionName>` tag on the reviewed commit. Verification can reuse the unsigned APK and mapping from a successful branch push of the same commit in this repository. If unavailable, the tag runs verification. Pull requests cannot supply release artifacts.
3. The [release workflow](.github/workflows/release.yml) checks the source, artifact, tag, metadata, native alignment and mapping, signs the APK and verifies its certificate. It creates a **draft**. If a draft or release already exists, review it manually. An interrupted upload can leave an incomplete draft.
4. Download all four draft assets. Substitute the version in `sha256sum -c LunaNet-<version>.apk.sha256` and `apksigner verify --verbose --print-certs LunaNet-<version>.apk`. Check the certificate against both the report and your independent fingerprint. Archive the matching R8 mapping with the signed build.
5. Test the signed APK, review the notes and publish manually. Keep the corresponding [source](LICENSE) available with the binary.

<!-- luna-tools begin -->
## Shared maintenance

This checkout builds independently. You can propose changes here without a second checkout.
The LunaFOSS maintainers sync the Gradle and Robolectric CI helpers, their download tests,
the APK checker and the Dependabot configuration from `luna-tools`. Run
`bash .github/scripts/test-ci.sh` after editing the scripts.

When updating dependencies, review licenses, notices and the final APK permissions.
After building the unsigned release with `ANDROID_HOME` set, run
`python3 .github/scripts/check-apk.py app/build/outputs/apk/release/app-release-unsigned.apk`.
Explain any permission change in the pull request and update `.github/apk-policy.json`
only after verifying why the installed app needs it.
<!-- luna-tools end -->
