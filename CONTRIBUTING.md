# Contributing to Shunt

Thanks for helping. This page covers how the code is organised, how to build and test it, and how releases are
made. [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) explains the design and the reasons behind it; read it before
changing anything in `core/model`, `engine/api` or an engine.

## Licence of contributions

Shunt is licensed under the GNU General Public License, version 3 or (at your option) any later version. By
submitting a change you agree that it is distributed under the same terms. Only contribute code you wrote or that is
available under a GPL-3.0-compatible licence, and say where third-party code came from.

## Layout

| Path | What lives there |
|---|---|
| `app/` | Application shell, wiring, navigation |
| `core/model/` | Shared contracts: tasks, telemetry, intake, `ShuntController`, settings |
| `core/data/` | Room database and settings store |
| `core/system/` | Controller implementation, queue policy, background execution, notifications, storage, remuxer, updater |
| `core/ui/` | Theme |
| `engine/api/` | `DownloadEngine` contract |
| `engine/http/` | Kotlin side of the HTTP/HLS/DASH engine; `rust/` holds the `shunt_http` crate |
| `engine/torrent/` | BitTorrent engine on libtorrent4j |
| `feature/intake/`, `feature/downloads/`, `feature/settings/` | Screens |
| `bridge-extension/` | Shunt Bridge browser extension |
| `fastlane/metadata/android/` | Store-style descriptions in English and Simplified Chinese |
| `.github/workflows/` | CI and release automation |

Feature modules depend only on `core/model` and `core/ui`. Engines depend only on `engine/api`. `core/system` sees
the engine contract but never a concrete engine. Keep it that way: a feature that needs something from an engine
asks `ShuntController` for it.

## Building and testing

The toolchain and the build commands are listed in the README under
[Build from source](README.md#build-from-source). Before sending a change, run whatever applies:

```sh
(cd engine/http/rust && cargo test --locked)       # Rust engine
./gradlew testDebugUnitTest assembleDebug          # Kotlin unit tests, debug APKs
(cd bridge-extension && npm test && npm run lint)  # extension tests, web-ext lint
```

CI runs the same three groups on every pull request.

**Rust FFI changes.** The UniFFI Kotlin bindings in `engine/http/src/main/kotlin/app/shunt/engine/http/ffi/` are
generated and checked in. After changing any exported item of the crate, run `engine/http/generate-bindings.sh` and
commit the regenerated file with the change.

**Contract changes.** `core/model` and `engine/api` are used by every other module. Change them deliberately, update
all implementations in the same pull request, and update [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) when the
behaviour a contract promises changes.

**Deep-link protocol.** `IntakeParser` in `core/model` and `bridge-extension/lib/payload.js` implement the two sides
of `shunt://add`. A change to one needs the matching change to the other, to the golden vectors in
`bridge-extension/test/fixtures/deeplink-vectors.json`, and to the protocol section of the README.

## Code style

- Kotlin: the official Kotlin style; Compose UI follows Material 3 and the tokens in `core/ui`.
- Rust: `cargo fmt` and `cargo clippy`; keep the FFI surface in `lib.rs` thin so logic stays testable with `cargo test`.
- JavaScript (extension): plain ES modules with JSDoc types, no bundler and no runtime dependencies.
- Comments explain *why* something non-obvious is done; do not narrate what the code already says.
- User-visible text goes into string resources, in English (`values/`) and Simplified Chinese (`values-zh-rCN/`); for
  the extension, into `_locales/en` and `_locales/zh_CN`.

## Releases

Releases are built by `.github/workflows/release.yml` when a tag `vMAJOR.MINOR.PATCH` is pushed. The version name
comes from the tag (passed to Gradle as `-Pshunt.versionName`), and the version code is
`MAJOR × 10000 + MINOR × 100 + PATCH`, so MINOR and PATCH must stay between 0 and 99.

```sh
git tag v0.2.0
git push origin v0.2.0
```

The workflow:

1. builds the Rust engine for `arm64-v8a`, `armeabi-v7a` and `x86_64` from source;
2. builds and signs the release APKs and renames them to `shunt-vX.Y.Z-<abi>.apk` and `shunt-vX.Y.Z-universal.apk`;
3. refuses to publish anything that is unsigned, signed with a debug certificate, signed with differing
   certificates, or (when configured) signed with a certificate other than the expected one;
4. stamps the tag's version into the extension manifest, tests, lints and zips it as `shunt-bridge-vX.Y.Z.zip`;
5. writes `SHA256SUMS.txt` and publishes a GitHub release with generated notes and the certificate fingerprint.

### Signing key

Create the key once and keep it safe. Every future update must be signed with it; Android refuses to update an app
signed with a different key, so a lost key means every user has to uninstall and reinstall.

```sh
keytool -genkeypair -v -keystore shunt-release.jks -alias shunt \
  -keyalg RSA -keysize 4096 -validity 10000
```

Keep the keystore outside the repository and never commit it.

Repository secrets (Settings → Secrets and variables → Actions):

| Secret | Value |
|---|---|
| `SHUNT_KEYSTORE_BASE64` | The keystore file, base64-encoded: `base64 < shunt-release.jks` (wrapped lines are fine) |
| `SHUNT_KEYSTORE_PASSWORD` | Keystore password |
| `SHUNT_KEY_ALIAS` | Key alias (`shunt` above) |
| `SHUNT_KEY_PASSWORD` | Key password |

With the GitHub CLI:

```sh
base64 < shunt-release.jks | gh secret set SHUNT_KEYSTORE_BASE64
gh secret set SHUNT_KEYSTORE_PASSWORD
gh secret set SHUNT_KEY_ALIAS
gh secret set SHUNT_KEY_PASSWORD
```

If any secret is missing the workflow fails before building; it never falls back to a debug key.

Optional repository variable `SHUNT_RELEASE_CERT_SHA256`: the SHA-256 fingerprint of the release certificate (hex,
with or without colons). When set, a release whose APKs carry any other certificate fails. Read the fingerprint with:

```sh
keytool -list -v -keystore shunt-release.jks -alias shunt | grep 'SHA256:'
```

### Building a signed release locally

The release build type takes its signing key from four environment variables:

| Variable | Meaning |
|---|---|
| `SHUNT_KEYSTORE_PATH` | Absolute path of the keystore file |
| `SHUNT_KEYSTORE_PASSWORD` | Keystore password |
| `SHUNT_KEY_ALIAS` | Key alias |
| `SHUNT_KEY_PASSWORD` | Key password |

```sh
export SHUNT_KEYSTORE_PATH=/secure/place/shunt-release.jks
export SHUNT_KEYSTORE_PASSWORD=… SHUNT_KEY_ALIAS=shunt SHUNT_KEY_PASSWORD=…
./gradlew assembleRelease -Pshunt.versionName=0.2.0
```

### The browser extension

The release zip is unsigned. Firefox release builds install only Mozilla-signed extensions; see
[docs/BRIDGE.md](docs/BRIDGE.md#signing) for signing with addons.mozilla.org credentials.

## Reproducible builds and third-party stores

Everything in the release is built from source on the CI runner, including the Rust engine, with pinned toolchain
versions and `--locked` dependency resolution. The one exception is libtorrent4j, whose Android native libraries are
prebuilt artefacts from Maven Central. That is acceptable for IzzyOnDroid; F-Droid's main repository requires native
code to be built from source, so an F-Droid build recipe would have to build libtorrent4j itself.
