# Installing and updating Shunt with Obtainium

[Obtainium](https://github.com/ImranR98/Obtainium) installs apps straight from their release pages and keeps them
updated. Shunt publishes every version as a GitHub release, so Obtainium can track it without any store in between.

## Add Shunt

1. Install Obtainium from its own releases page or from F-Droid / IzzyOnDroid.
2. In Obtainium, tap **Add app** and enter the repository URL given in the README's
   [Repository](../README.md#repository) section as **App source URL**.
3. Leave **Include prereleases** off unless you want test builds.
4. Keep **Attempt to filter APKs by CPU architecture if possible** on. Each release carries one APK per ABI
   (`shunt-vX.Y.Z-arm64-v8a.apk`, `-armeabi-v7a.apk`, `-x86_64.apk`) and a `-universal.apk`; with the filter on,
   Obtainium picks the one for your phone.
   If it still asks you to choose, or you want to force a variant, set **Filter links by regex**, for example
   `arm64-v8a\.apk$` or `universal\.apk$`.
5. Optional but recommended: put the release key's certificate fingerprint into **Expected signing certificate
   hashes**. Each release's notes list it as "APK signing certificate SHA-256". Obtainium then refuses any APK signed with
   a different key.
6. Tap **Add**, then **Install**.

Setting names above are those of Obtainium's current source; older Obtainium versions may word them differently.

## Updates

Obtainium checks the repository's latest release in the background and offers the update. Shunt's own update check
(Settings → About) looks at the same releases; you can turn one of them off to avoid duplicate notifications.

Every release is signed with the same key. Android refuses to install an update signed with a different key over an
existing installation, and Shunt's own updater additionally verifies the certificate before handing the APK to the
installer.

Version codes are derived from the version name (`major × 10000 + minor × 100 + patch`), so Obtainium's version
comparison and Android's downgrade protection agree.

## Verifying a download by hand

Each release has a `SHA256SUMS.txt`:

```sh
sha256sum --check --ignore-missing SHA256SUMS.txt
```

To check the signing certificate of an APK with the Android SDK build tools:

```sh
apksigner verify --print-certs shunt-vX.Y.Z-arm64-v8a.apk
```

and compare `Signer #1 certificate SHA-256 digest` with the value in the release notes.

## Rate limits

Obtainium queries the GitHub API anonymously, which allows 60 requests per hour per IP address. If many tracked apps
come from GitHub and checks start failing, add a GitHub personal access token in Obtainium's settings (no scopes are
needed for public repositories).
