# mega-client: design notes

Based on reading the code of the MEGA Android app (`meganz/android`, master as of 2026-11-30) and the MEGA SDK (`meganz/sdk` v10.23.0). These conclusions come from reading the code, not from profiling your account. Step 0 below shows how to confirm them on your account.

---

## 1. Why the official app falls over on large accounts

### The core constraint: one global SDK lock

Each synchronous `MegaApi` call takes the same `std::recursive_timed_mutex` (`sdkMutex`) that the SDK worker thread holds while it runs. That includes `getChildren`, `getNodeByHandle`, `getNumChildFiles`, `httpServerStart`, `httpServerGetLocalLink` and others. While the worker is busy, every one of those calls waits, from whatever thread made it.

Everything below either holds that lock for too long or calls into it too often.

### Large transfers → can't navigate

1. **Folder transfers are enqueued in one pass under the lock.** In `MegaApiImpl::sendPendingTransfers` (sdk `src/megaapi_impl.cpp`), the main queue yields after 100 items or 100 ms (`canSplit`). Folder and batch transfers use their own queue, though, and the code says explicitly *"we need to process in one shot"* (`canSplit = !queue`). A folder of 50k files therefore holds `sdkMutex` for the whole enqueue and calls `fireOnTransferStart` once per file while it does.
2. **Every callback is posted to the Android main thread.** The app builds `MegaApiAndroid`, whose `runCallback` is `new Handler(Looper.getMainLooper()).post(...)`. Each start, update and finish of each file is a `transfer.copy()` on the SDK thread plus a Runnable on the UI looper. The app then buffers these and writes them to Room every 2 s (`MonitorAndHandleTransferEventsUseCase`), but the per-event cost on the main looper is already paid by then.
3. **Browsing makes many locked calls per row.** `NodeRepositoryImpl.getNodeChildren` fetches the *entire* child list with no paging. It then starts one coroutine per node on `Dispatchers.IO`. `FolderNodeMapper` makes about 8 SDK calls per folder row, including `getSyncs()`, which returns every sync, once per row. `FileNodeMapper` makes about 2 per file. A folder with 2,000 entries means thousands of lock acquisitions, all competing with a worker thread that is enqueuing transfers. Dispatchers.IO has 64 threads, and they fill up with blocked callers, which stalls unrelated IO work too.

### Video preview doesn't even open

`VideoPlayerViewModelV2.buildPlaybackSourcesByNodes` resolves a playback URI for **every item in the queue** and waits for all of them (`awaitAll()`) before calling `updatePlaybackSources`. Nothing plays until that finishes. Each item costs:

- a local-copy lookup, with a fingerprint over the file's content when a candidate exists
- `httpServerGetLocalLink`, which takes `sdkMutex`

When the player is opened from the Videos section (`VIDEO_BROWSE_ADAPTER`), the queue is **every video in the account**. The code's own comment admits it *"takes minutes on 1000+ item queues"*, and that is without a large transfer holding the lock. The player also subscribes to the global transfer-event stream.

### Gray screen on startup

- `GlobalStateViewModel.rootNodeExistsFlow` starts as `false`, so the UI stays in `Loading` until `fetchNodes` completes.
- The SDK's cached path (`MegaClient::fetchnodes` → `fetchsc`) loads the local DB quickly. It still doesn't report success until a `ug` (get user data) network round trip finishes, plus a sync "sensitive data" fetch when syncs are on.
- Just before it reports success, it resumes all cached transfers (`enabletransferresumption()`). With a large pending transfer, every resumed transfer's callbacks are queued on the main looper **ahead of** the `fetchNodes` `onRequestFinish`.
- When the local cache has been dropped (after a reload, logout or upgrade), the full path downloads the whole tree. `NodeManager::initCompleted_internal` then walks the entire tree for node counters and builds DB indexes. On a 1–2 TB account that's the "minutes" case.
- About 27 post-login initialisers then run, several of them transfer-related.

---

## 2. What to do differently

### 0. Measure first

Turn on SDK logging (`MegaApiJava.setLogLevel(LOG_LEVEL_DEBUG)` plus a logger) and look for the fetch-nodes stats line (`fnstats`: `timeToCached`, `timeToResult`, mode DB vs API). That shows whether your gray screen is the cached path waiting on the network or a full reload.

### A. Threading model (the single biggest win)

- **Use `MegaApiJava`, not `MegaApiAndroid`.** Pass `new AndroidGfxProcessor()` yourself. Callbacks then run inline on the SDK thread instead of being posted to the UI.
- **Do almost nothing in callbacks.** Transfer callbacks only write into a conflating `ConcurrentHashMap<tag, TransferSnapshot>` plus a few aggregate counters, then signal a dirty flag. The UI samples at about 5 Hz. Nothing ever posts per event to the main thread.
- **Never call `MegaApi` from the main thread.** Route every synchronous SDK call through one gateway on a dedicated `Dispatchers.IO.limitedParallelism(2)` ("sdk reads"). A blocked SDK can then starve only SDK work, not Room, Coil or the rest of IO.
- **Cancel stale reads.** Every listing or search gets a `MegaCancelToken`, cancelled when the user navigates away.

### B. Transfers

- **Don't submit huge folder transfers to the SDK as one folder transfer.** Instead:
  1. Walk the local tree yourself, off the SDK thread.
  2. Create the remote folder skeleton (batched `createFolder`).
  3. Feed files with per-file `startUpload(localPath, parent, name, mtime, appData, isSourceTemporary, startFirst, cancelToken, listener)` in chunks of a few hundred.
  4. Share one `MegaCancelToken` per batch and tag files with `appData` for grouping.

  Per-file transfers go through the main queue, which yields every 100 items or 100 ms. Downloads work the same way with per-file `startDownload(..., cancelToken, collisionCheck, ...)`.
- **Store batches, not individual transfers.** Persist only batch rows, the in-flight window and a capped completed history. The transfers screen pages through the batch instead of rendering every row.
- **Let previews jump the queue.** Pause or throttle background transfers while previewing, using `setMaxDownloadSpeed` / `setMaxUploadSpeed`, which the app never calls. Use `moveTransferToFirst` for user-requested items.

### C. Browsing

- **Page listings.** Use `getChildren(MegaSearchFilter, order, cancelToken, MegaSearchPage(offset, limit))`. The app already does this for search and photos, but not for folder browsing.
- **Compute extra details lazily.** Child counts, versions and sensitivity are computed only for visible rows, in one batched call per page. Call `getSyncs()` once per listing.
- **Keep a stale-while-revalidate cache.** Persist a small snapshot of recently opened folder listings, with names, sizes, handles and thumbnail paths. Cold start renders the last-seen root or folder **immediately** from that cache, with a "syncing" banner until `fetchNodes` completes. Actions that need the SDK are disabled until then. This removes the gray screen whatever the SDK is doing.
- **Size the node cache for big accounts** with `setLRUCacheSize`, which the app never calls.

### D. Video and audio

- **Play first, build the queue later.** Start the tapped item at once, then fill in the rest of the queue. Every item is a `mega://<handle>` URI, so nothing is looked up for an item until ExoPlayer opens it.
- **No local HTTP server.** The app reads media through a Media3 `DataSource` (`MegaStreamDataSource`) over `startStreaming(node, startPos, size, listener)` and `onTransferData`. `startStreaming` only queues a request and doesn't take `sdkMutex`, and there's no port to clash with the official app's server. Data arrives on the SDK thread, which must not block, so the source asks for bounded chunks (256 KiB growing to 4 MiB, two at a time, at most 16 MiB ahead of playback) instead of throttling the callback. Closing or seeking cancels outstanding chunks.
- **Show playback errors.** A failed item shows the error and a Retry button, rather than a black screen.

### E. Startup

- Render from the snapshot cache before `fetchNodes`.
- Defer every non-essential initialiser until after first frame and idle: chat, camera uploads, PSA, purchases and so on.
- Fetch nodes once. Detect full reloads (fnstats mode API) and show real progress from `onRequestUpdate` (`transferredBytes` / `totalBytes`).

---

## 3. SDK capabilities the app doesn't use

I checked each one against the app's main sources with grep.

| SDK API | What it enables |
|---|---|
| `startStreaming` + `onTransferData`, `setStreamingMinimumRate` | Byte-range streaming straight into a player or `DataSource`, with no local HTTP hop |
| `setMaxDownloadSpeed` / `setMaxUploadSpeed` | Bandwidth limits (user setting, or automatic while previewing) |
| `setDownloadMethod` / `setUploadMethod` | Alternative-port transfers for restrictive networks |
| `moveTransferUp` / `moveTransferDown` | Fine-grained reordering of the queue (the app only has move-to-first and move-before) |
| `ftpServerStart`, `httpServerEnableFolderServer`, `httpServerGetLocalWebDavLink` | Expose the drive over FTP or WebDAV on the device or LAN, so VLC, Kodi or file managers can browse and play it |
| `setScheduledCopy` | Scheduled backups to MEGA with a cron-like period and retention (`numBackups`) |
| `setSyncRunState` | Per-sync run or suspend control |
| `setLRUCacheSize` | Tune the node RAM cache for large accounts |
| `catchup` | Know when the client is fully caught up with the server, which gives an honest "up to date" indicator |
| `setDefaultFilePermissions` | Permissions for downloaded files |
| `getChildren(..., MegaSearchPage)` for browsing | Paged folder listings (the app pages only search and photos) |

---

## 4. Proposed module shape

```
:sdk-gateway   MegaApiJava wrapper: single SDK-read dispatcher, cancel tokens,
               conflated transfer/node event state, no main-thread callbacks
:data          snapshot cache (Room), batch transfer store, paging sources
:feature:drive paged browser, stale-while-revalidate
:feature:transfers  batch-level UI, chunked enqueue engine
:feature:player     Media3 with lazy ResolvingDataSource (later: startStreaming DataSource)
```

---

## 5. Deferred: shrinking the SDK per app

The app owns its SDK build (`megasdk/` submodule, `:mega-sdk` module) so that, once it is feature-complete, the SDK can be cut down to what the app actually calls. Measured on SDK v10.23.0 (arm64, stripped `libmega.so` 30.6 MB):

- `libmega.so` exports 40,589 symbols, but Java only calls 2,644 `Java_*` entry points. Every exported symbol counts as used, so the linker keeps everything. The export tables alone are about 3.4 MB.
- Code by component: SDK core 4.6 MB, MediaInfo 3.6 MB, OpenSSL 2.2 MB, Java bindings 1.2 MB, sync engine 0.9 MB.
- The consumer keep rule covers all of `nz.mega.sdk.**`, so R8 can't remove any SDK Java classes.

Planned steps, in order:

1. Export only `Java_*` and `JNI_OnLoad` (hidden visibility or a version script), plus `--gc-sections` and `--icf=all`.
2. Turn off SDK features the app doesn't use: `ENABLE_CHAT`, `ENABLE_SYNC`. Turning off `ENABLE_MEDIA_FILE_METADATA` would save the most, but uploaded videos would lose duration and codec info.
3. R8 and resource shrinking for release builds, with exact keep rules for the Java classes and callbacks the native code looks up by name.
4. Optional: after R8, export only the native methods that survived, so the linker can drop more. Much of the SDK stays reachable through its central request and action-packet dispatch, so measure before committing to it.

Separately, ship per-ABI APKs or an App Bundle; a phone then installs one architecture instead of four.
