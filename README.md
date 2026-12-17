# mega-client

An Android client for MEGA built on the MEGA SDK, designed to stay responsive on very large accounts. See [DESIGN.md](DESIGN.md) for why it is built this way.

## Setup

You need JDK 21, the Android SDK, and `cmake`, `swig` and `git` on your `PATH` (`brew install cmake swig`). Clone with `--recurse-submodules`, or fetch the SDK submodule in an existing checkout:

```bash
git submodule update --init
```

Build and install:

```bash
./gradlew :app:installDebug
```

The MEGA SDK is built from source. `megasdk/` is a git submodule pinned to an upstream SDK tag, and the `:mega-sdk` Gradle module compiles it with the NDK version pinned in `mega-sdk/build.gradle.kts`. The build also fetches vcpkg into `.cache/vcpkg` and builds the SDK's C/C++ dependencies there.

Two things change the SDK as it's built, and leave the submodule as it is:

- `mega-sdk/patches/*.patch` are applied to the submodule for the build and taken out afterwards. `encrypt-databases.patch` encrypts the SDK's databases with a key the app sets (`nz.mega.sdk.DatabaseKey`). `thumbnails-in-memory.patch` returns thumbnails and previews in memory instead of writing them, so the app can encrypt them first. `download-sink.patch` hands the bytes of a download into a folder named `mega-client-sink` to the app instead of writing them, so private downloads go through the SDK's queue and checks and are encrypted before they're stored.
- `mega-sdk/vcpkg-ports/sqlite3` replaces vcpkg's SQLite with [SQLite3 Multiple Ciphers](https://github.com/utelle/SQLite3MultipleCiphers), which is the same SQLite with page-level encryption added.

The first build of each CPU architecture takes several minutes; later builds are incremental. By default all four architectures are built. To build fewer while developing, set the `megaSdk.abis` Gradle property, for example in `~/.gradle/gradle.properties`:

```properties
megaSdk.abis=arm64-v8a
```

To move to a new SDK version, check out its tag in the submodule and commit the change:

```bash
git -C megasdk fetch --depth 1 origin tag v10.24.0 && git -C megasdk checkout v10.24.0
```

Files are reached through the Storage Access Framework, so the app needs no storage permission. On the first download it asks you to choose a download folder, which you can change later in Settings. Uploads read the files and folders you pick directly.

The SDK's Android filesystem layer looks for a Java class named `mega.privacy.android.data.filewrapper.FileWrapper` and sends all its file access through it. The app has its own implementation (`app/src/main/java/mega/privacy/android/data/filewrapper/FileWrapper.kt`). It handles plain paths and `content://` documents alike, so downloads write straight into the picked folder.

## CI and releases

`.github/workflows/build.yml` builds the APKs on every push and pull request: one APK per CPU type plus a universal one, with a `SHA256SUMS` file. Every push to `main` replaces the **Development build** pre-release (tag `dev`), for installing the latest build on a phone. Pushing a `v*` tag publishes a versioned GitHub Release.

### In-app updates

Each release also carries an `update.json` (`scripts/update-manifest.py`) with the build's version code (the workflow run number), its channel (`stable` for tags, `preview` for `main`) and each APK's size and SHA-256. **Check for updates** in the drive screen's menu reads the releases, offering preview builds if **Include preview builds** is on in Settings (the default on a preview build). It downloads the APK for the phone's CPU type, checks it against `update.json`, and installs it with `PackageInstaller`. Android 12 and later install it without a confirmation screen once the app is allowed to install apps, which it asks for the first time; older versions show Android's one-tap confirmation.

Local builds report the channel `local` and have no update check, because a release signed with a different key can't install over them. To test the flow, build two debug APKs with `-PappChannel=preview`, different `-PappVersionCode` values, and `-PappUpdateFeed=http://10.0.2.2:<port>/releases` pointing at a local copy of the GitHub releases JSON.

The SDK is built for each CPU type in a separate parallel job. Two caches keep this fast:

- **The finished `libmega.so`:** keyed on the SDK commit, the build scripts, the triplets and the NDK version. When none of those change, the native jobs skip building entirely.
- **vcpkg's packages:** when the SDK changes, a job restores the most recent package cache, and vcpkg rebuilds only the dependencies whose own hash changed. The cache is trimmed to what the build used before it is saved.

Dependencies are built in release mode only (`mega-sdk/vcpkg-triplets`).

Tagged releases need a signing key in the repository secrets. Android only installs an update if it's signed with the same key as the installed app, so create the key once and keep a backup:

```bash
keytool -genkeypair -v -keystore mega-client-release.jks -alias mega-client -keyalg RSA -keysize 4096 -validity 36500
```

```bash
base64 -i mega-client-release.jks | gh secret set MEGA_CLIENT_KEYSTORE_BASE64
```

Also set `MEGA_CLIENT_KEYSTORE_PASSWORD`, `MEGA_CLIENT_KEY_ALIAS` (`mega-client` above) and `MEGA_CLIENT_KEY_PASSWORD` with `gh secret set <name>`, which prompts for the value. Pushes to this repository are signed with this key; pull requests from forks can't read secrets, so their builds are signed with a throwaway debug key.

## Layout

| Package | What it does |
|---|---|
| `sdk` | `SdkGateway`, the only class that calls the SDK. It runs callbacks on the SDK thread, sends locking calls through a dedicated dispatcher and coalesces node updates. It also holds the thumbnail and preview loader and the streaming data source for the player. |
| `session` | Login, two-factor sign-in and session resume. Screens never block on it. |
| `data` | Snapshot cache of recently viewed folders, so the app shows something immediately on a cold start. |
| `recents` | Recently added and updated files across the drive (the SDK's recent actions), cached for an instant Home screen. |
| `notes` | Note to self, kept in a "Note to self" drive folder: text notes are small `note-<time>.txt` files and sent files are uploaded there. MEGA's own Note to self lives in MEGAchat, whose licence only allows reviewing the code, so this app doesn't use it. |
| `update` | In-app update check and install (see In-app updates above). |
| `transfers` | Chunked transfer engine (never uses SDK folder transfers), batch persistence and the foreground service. |
| `mega-sdk` (module) | Builds the SDK submodule into `libmega.so` and its Java bindings. |
| `ui` | Home (Recents), paged drive browser, Note to self, transfers screen, a media viewer that swipes through photos and videos in the order their list shows them (frame-stepping while paused), and a lazy-queue audio player. A bottom bar on phones, a side rail on wide and unfolded screens. |

## Known gaps

- Not built yet: search, rename, move, shares, links, offline, camera uploads.
- No chat with other people: MEGA's chat library (MEGAchat) is licensed for code review only.
