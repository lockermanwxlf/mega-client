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

The first build of each CPU architecture takes several minutes; later builds are incremental. By default all four architectures are built. To build fewer while developing, set the `megaSdk.abis` Gradle property, for example in `~/.gradle/gradle.properties`:

```properties
megaSdk.abis=arm64-v8a
```

To move to a new SDK version, check out its tag in the submodule and commit the change:

```bash
git -C megasdk fetch --depth 1 origin tag v10.24.0 && git -C megasdk checkout v10.24.0
```

Folder uploads and downloads need "All files access", which the app asks for when you first use them. Downloads go to `Download/mega-client`.

## Layout

| Package | What it does |
|---|---|
| `sdk` | `SdkGateway`, the only class that calls the SDK. It runs callbacks on the SDK thread, sends locking calls through a dedicated dispatcher and coalesces node updates. It also holds the thumbnail and preview loader and the streaming server. |
| `session` | Login, two-factor sign-in and session resume. Screens never block on it. |
| `data` | Snapshot cache of recently viewed folders, so the app shows something immediately on a cold start. |
| `transfers` | Chunked transfer engine (never uses SDK folder transfers), batch persistence and the foreground service. |
| `mega-sdk` (module) | Builds the SDK submodule into `libmega.so` and its Java bindings. |
| `ui` | Paged drive browser, transfers screen, lazy-queue video and audio player, and image preview. |

## Known gaps

- No `content://` access from the SDK. That needs a `FileWrapper` Java class the SDK looks up by name, and this app doesn't implement it. Picked files without a filesystem path are copied to the cache before uploading.
- Not built yet: search, rename, move, delete, shares, links, offline, camera uploads, chat.
