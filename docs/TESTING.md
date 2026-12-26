# Testing — player, streaming and TV focus

Last full run: 2026-12-27 on `sony_API_34` (Android TV API 34, arm64-v8a, 1920x1080),
debug build `1.3.8-273c3a-dirty` — **57/57** checks (including TC-L1–L8 and
TC-B1–B22).

## Automated UI regression

```bash
python3 scripts/e2e_player_regression.py --serial emulator-5554
```

Requirements:

- the debug build (`app.tellygram.debug`) is installed and logged in;
- the default chat `TG-电影-4k` has video media (the script reads the focused
  card's duration; `--duration` is `auto` by default, or pin a label), plus a
  long-caption photo for the three-line clamp check;
- the `Rose` channel contains photos and the archived `ZYjia资源家丨精品 vip群`
  channel contains an album;
- the app starts in English (the L block restores English before the player
  checks);
- adb is on `PATH` (or `--adb` / `$ADB`); the script uses Python stdlib only.

The script force-stops and starts the app, drives everything with D-pad keys
(`adb shell input keyevent`) and reads UI state through `uiautomator dump`.
It passes 57/57 checks:

| Group | Checks |
|---|---|
| C | cold start reaches Home in 20s; chat row focused; video cell focused |
| P | first frame within limit; `probeTail(...): moov at` present; no `playback error` |
| F1–F7 | frames change while playing; controller shows time/buttons; UP focuses play; Play/Pause toggles the label and freezes/changes frames |
| F8–F10 | seeker RIGHT advances ~10s; controller auto-hides after 4s; Center shows it again |
| F11–F14 | Speed popover lists 0.5x/1.0x/1.5x/2.0x; selecting 1.5x is read back after reopening |
| F15–F16 | Aspect popover lists Original / 1:1 / 4:3 / 16:9 |
| F17–F19 | Info sheet opens with metadata; Back closes it and Info button regains focus |
| F20–F21 | Back returns to the chat with the same cell focused; reopening resumes near the last position |
| L1–L8 | Preferred Language: starts `[en]`; lists all three locales; switch 简体中文 → `[zh-CN]` and 繁體中文 → `[zh-TW]` are immediate; **every** switch survives a force-stop cold start via `cmd locale get-app-locales`; switch back to English before the player checks |
| B1–B22 | Preferred Browsing Mode: Normal/Immersive options and force-stop persistence; Immersive hides filter chips and renders one 544×412dp card; Down/Up/Left/Right behavior; video metadata order; Rose photo metadata/no duration; 3-line caption clamp; archived ZYjia mosaic album (Center opens its Albums popup); switch back to Normal |

Notes:

- A single `uiautomator dump` can take longer than the 4s controller auto-hide.
  The script polls (`poll_cond` / `poll_times`) and keeps the controller focused
  on a button while it reads, so do not replace those polls with a single dump.
- Duration text can be `h:mm:ss`; the time regex must accept both `m:ss` and
  `h:mm:ss` (this was a real bug in the first version of the script).
- The script leaves the app playing the test video. Run it with the app logged
  in; it never taps coordinates and does not need a touchscreen.
- The 57/57 run above used the dynamic TG photo-scan path. The photo checks
  were afterwards simplified to use the stable Rose channel (manually confirmed
  `275×183 / JPEG / 6.5KiB`); the complete suite was not rerun after that edit
  at the user's request.

## Manual network-condition tests

`adb emu network speed` did **not** throttle TDLib's traffic to the host proxy
`10.0.2.2:7890` on this setup. Use the transparent SOCKS5 relay instead:

```bash
echo 0 > /tmp/tvgram_throttle_rate
nohup python3 scripts/socks_throttle.py 17891 7890 /tmp/tvgram_throttle_rate &
# local.properties: PROXY_PORT=17891
./gradlew :app:assembleDebug -Pabi=arm64-v8a
adb install -r app/build/outputs/apk/debug/1.2.1-d0f5f6-dirty-arm64-v8a.apk
```

Afterwards restore `PROXY_PORT=7890`, rebuild, install, and kill the relay.
The rate file is in **bytes per second**; `0` means unlimited.

| Case | Rate | Result (2026-12-23, TDLib 1.8.0 build) |
|---|---|---|
| slow network | `600000` (~4.8 Mbps) | tail 4 MB took 5.3s; first frame **8.6s** (normal 3.1s) |
| tail timeout | `100000` (~0.8 Mbps) | after 20s: `probeTail: tail did not arrive in time (offset=… prefix=2128869 need=4194304)`; fallback resumed sequential download; after restoring `0`, first frame at **101.7s**, no playback error |

## Manual player checklist (2026-12-23)

| Area | What was checked | Result |
|---|---|---|
| tail prefetch | 1.56GB non-faststart video: moov found in tail, 3.1s first frame; reopen 3.8s | ✅ |
| tail prefetch | 2.05GB video: moov found (2.81MB); four consecutive reopens | ✅ |
| playback | frames differ 2s apart; seek +10s / −10s (`1:11→1:23→1:34→1:27`) | ✅ |
| seek | 5:08 and 15:27 positions jump in ~1.4s | ✅ |
| seek (throttled) | seek to an unbuffered 5:00 at 600KB/s: `read: waiting (downloaded=81MB)`; after unlimited restored, download catches up and playback resumes | ✅ |
| auto-hide | controller hides ~4s after seeker focus; Center shows it again | ✅ |
| Speed | 1.5x selected; reopening the popover focuses 1.5x | ✅ |
| Aspect | 原始比例 / 1:1 / 4:3 / 16:9 popover | ✅ |
| Info | sheet shows duration 1:14:58, 1920×1080, 1.88GB, HEVC 3.4Mbps, AAC 2ch; Back restores focus | ✅ |
| Next / strip | controller Next switches to the next video; VideoStrip RIGHT+Center does too | ✅ |
| resume | Back and reopen resumes at the saved position (74s→77s; 85s→87s) | ✅ |
| unsupported codec | archived-channel HEVC 10-bit video: error page with text and focused Try again | ✅ |
| popups | chat long-press context menu, delete confirm dialog, album popup, text popup | ✅ |
| archive | Archived Chats → channel → Video filter: 15 videos from 108 messages; opened album + member | ✅ |
| startup race | `GoToHome` was lost with replay-0 SharedFlow before the collector; moved to `Channel(BUFFERED)`; multiple cold starts | ✅ |
| no-moov fallback | archived album member 2,530,463,190B: `no moov in the last 4194304B` → sequential download → first frame after 68.6s, no error | ✅ |
| play to end | seek to `2:04:10` of `2:04:21` → STATE_ENDED → `deleteLocalFile(2328)` + `startStreaming(2326)` (auto-next) | ✅ |
| cache eviction | active streaming path now protected from duplicate-fileId eviction (see below); active video kept playing | ✅ |
| windowed seek | 1:36:18 / 2.6GB: controller at ~1:30 → 60×RIGHT (+600s) → `outside window [0,+64MB) — re-point` / `resetStreamWindow(windowStart=…)` → 10:12, frame back in **1.3s**, no error | ✅ |
| windowed playback | after the seek, position advanced 10:12 → 10:41 with frames moving; window resets 0 → 67MB → 0 → 67MB … (see thrash note) | ✅ |
| bounded window | window `limit=67108864` (64MB); current temp sparse file apparent 83MB / ~2–5MB blocks in flight instead of the whole 2.6GB | ✅ |

## TDLib 1.8.72 / int53 upgrade (2026-12-23)

Replaced the 1.8.0-era JNI binding with the prebuilt
[TGX-Android/tdlib](https://github.com/TGX-Android/tdlib) 1.8.72 bundle
(commit `efc8bd0…`, package `org.drinkless.tdlib`):

- `libtd/src/main/java/org/drinkless/tdlib/{TdApi,Client}.java`
- `libtd/src/main/libs/<abi>/{libtdjni,libsslx,libcryptox,libc++_shared}.so`
  (android-21 libtdjni + openssl; `libc++_shared.so` from NDK 30.0.16248370)
- `TdClient` calls `System.loadLibrary("tdjni")` before `Client.create` — the TGX
  `Client` has no static loader (Telegram X loads it elsewhere).
- API migrations: `SetTdlibParameters(...)` is flat and takes a
  `databaseEncryptionKey`; `AuthorizationStateWaitEncryptionKey` is gone; user
  names come from `usernames.activeUsernames`; `isVerified` →
  `verificationStatus != null`; `bio` is `FormattedText`; `SearchChatMessages`
  gained topic/sender parameters and returns `FoundChatMessages`; `ViewMessages`
  takes a `MessageSource`; `AddProxy` takes a `Proxy` object;
  `TdApi.Function<*>` is generic; the TGX `Client` has no `close()`.

After the upgrade:

- a **2,605,889,364-byte (2.6GB, > Int.MAX_VALUE) video** opens: tail probe found
  moov at 2,603,254,568 and the first frame arrived in 13.0s; e2e 27/27 passes;
- an archived `人前…` channel (105 videos) was scanned via a temporary "big items"
  log: candidates up to 4,090,926,752 bytes. Index 12,
  **4,025,687,165 bytes (4.03GB) / 1:27:55**, opened: tail probe said no moov →
  fallback; this file is faststart, so the first frame arrived in 3.2s, controller
  showed `0:24 / 1:27:54` and the frames advanced. `video.fileSize` was never set
  (only audio had it) — now filled with `video.video.size`;
- the same chat's duration labels changed after the TDLib data refresh
  (`1:00:47` → `1:36:18` → `2:06:27`, …); at that point the e2e used `2:06:27`
  (today the script reads the focused card's duration automatically).

### FFmpeg video software fallback (2026-12-25)

NextLib 1.7.1-0.9.0 (the Media3 1.7.1-aligned build; GPL-3.0) is wired
through `NextRenderersFactory` in `PlayerEngine`:

- normal playback: `EXTENSION_RENDERER_MODE_ON` (platform MediaCodec stays first;
  FFmpeg extension renderers fill in when a format exceeds platform capability)
- on a runtime `UnsupportedCodec` error the player retries once with
  `EXTENSION_RENDERER_MODE_PREFER` (FFmpeg video first)

Result for `TG-电影-4k` ALL grid, last row, second item `1:37:37` (fileId 1873,
2,594,471,216 B, HEVC Main10 1720x720 30fps 10-bit): before this it failed with
`NO_EXCEEDS_CAPABILITIES` on `c2.android.hevc.decoder`; after adding NextLib the
log shows `Loaded FfmpegVideoRenderer` and it plays: first frame 3.3s, controller
`0:12 / 1:37:36`, frames differ, no playback error. (The ON-mode selection chose
FFmpeg directly, so the PREFER retry path was not needed for this file.)

The e2e sample at that point, `2:06:27` (3,412,772,797 B, 1920x1080), still uses
`c2.android.hevc.decoder` (MediaCodec), first frame 27.3s with a 60s limit; e2e
27/27 after the duration refresh. License is now GPL-3.0 with
`THIRD_PARTY_NOTICES.md` listing NextLib and FFmpeg.

The archived no-moov sample also exposed a cache-eviction bug: two fileIds pointed
at the same local path; `enforceCacheQuota` evicted one while the other was still
streaming it → `IOException: no local path for file …` / `downloaded=0`.
`enforceCacheQuota` and `evictInactiveLocalFiles` now also protect the
`streamingStates[…] .path` values (not just fileIds).

Not covered yet:

- files larger than 4.1GB (the largest verified is 4.03GB);
- a full-length playback to the end without seeking near it (the end transition
  was exercised by seeking to `2:04:10` and letting it play out);
- sign-out/restart with the new `Client` (no `close()` any more — the code only
  drops the reference after AuthorizationStateClosed).

## Windowed DataSource (2026-12-23)

`TdFileRepository.resetStreamWindow(fileId, pos)` now selects a **64MB window
aligned down from `pos`** (`windowStart = pos / windowBytes * windowBytes`) and
requests `DownloadFile(windowStart, limit=min(windowBytes, expected-windowStart))`
instead of downloading from 0. `windowBytes` is capped at 64MB (32–64MB by RAM).
`TdDataSource.read`:

- serves tail-moov reads from the tail side file first (tail prefetch still works);
- returns END once `pos >= expectedSize`;
- if `pos` is outside `[downloadOffset, downloadOffset + windowBytes)`, calls
  `resetStreamWindow(fileId, pos)` and re-opens via the existing `openStreamFile`
  retry loop (handles the deleted inode/ENOENT race);
- uses `downloadOffset + downloadedPrefixSize` as the readable frontier;
- `handleUpdateFile` ignores prefix/offset updates whose `downloadOffset` does not
  match the current window (stale updates from the previous range);
- a window reset preserves `tailPath/tailStart/tailEnd`, so the moov side file
  survives seeks; `DeleteFile` drops the previous window before the new range.

Observed: a +600s seek from ~1:30 returned a frame in 1.3s at 10:12 (no 30s wait
and no error). Rapid 60×RIGHT seeks leave multiple pending reads: logs alternate
`268MB↔67MB` windows (thrash) while the position still advanced 10:12→10:41 in
~40s. A follow-up could cancel stale DataSource reads instead of letting each
re-point the shared window.

## In-app update (2026-12-25)

Settings → Check for updates keeps the existing "version available" dialog; its
confirm button is now **Update** (was "Open download page").

- `PersonalUpdateWorker` (WorkManager, network-constrained) POSTs
  `https://tellygram.app/ci/request` with the APK's embedded `TG_API_ID` /
  `TG_API_HASH` and the device ABI, then polls `/ci/job/<jobId>` every 5s for
  up to 8 minutes. On `done` it downloads the single-use URL and verifies
  `sha256`, size, package name, versionName/versionCode and signer before
  returning `Result.success(apk path)`.
- Since **v1.3.6** the Running/Ready/Failed dialogs are gone. After Update,
  WorkManager runs silently. The Settings → About → Check for updates row
  shows the state: Running → `Preparing update in the background…`, Ready →
  `Update downloaded — press OK to install` (press OK → system installer),
  Failed → `Update failed — press OK to retry` (press OK →
  `startUpdate(same target)`). With the row idle, Check for updates still
  opens the Available dialog when a newer release exists; UpToDate and
  Failed show a standard Toast (`LENGTH_SHORT` / `LENGTH_LONG`) and leave
  focus on the Check for updates row (no dialog).
- `MainViewModel` observes the WorkManager `WorkInfo` by id and maps it to
  `UpdateUiState`. When Ready, `AppNavHost` calls `maybeAutoInstall()` only
  while the lifecycle is RESUMED and the route is not `PLAYER` /
  `PLAYER_AT` / `AUDIO_PLAYER`, so the system installer opens directly with no
  in-app dialog. It tries once per downloaded version; after cancelling the
  installer the Settings row is the manual entry. If completion happens while
  the app is backgrounded or in the player, it stays Ready and the first
  resume outside the player auto-opens the installer (a new app process tries
  again). The work id is persisted in SharedPreferences so a process restart
  resumes the state.
- Manifest adds `REQUEST_INSTALL_PACKAGES` and a FileProvider over
  `filesDir/updates/` (moved from cacheDir in v1.3.6 so a deferred APK
  survives). On Android 8+ the first Install opens the system "install
  unknown apps" permission screen; installation itself always needs the
  user's confirm in the system installer.

Version check: `fetchLatestRelease` sends a GET to the public, unauthenticated
`https://api.github.com/repos/bling0390/tellygram/releases/latest` (not the
tags endpoint) with `Accept: application/vnd.github+json` and
`User-Agent: tellygram`, then compares `tag_name` numerically with the
installed version. All app installs call this same public endpoint without a
token. GitHub limits unauthenticated REST requests to 60/hour per egress IP;
our E2E runs hit 403 (`x-ratelimit-remaining: 0`) on shared IPs and it
surfaced as the Http failure Toast. `releases/latest` returns the latest
published (non-draft, non-prerelease) Release, so a pushed tag without a
GitHub Release is not seen.

Unit tests cover the Available dialog, the UpToDate/Failed Toast and focus
retention, and the state row (`SettingsScreenTest`: Update callback,
Preparing label, Ready → install, Failed → retry target). `/ci/request` was
validated live with the v1.3.1 universal job (280s, size 63,418,882, sha256
match).

### End-to-end (2026-12-25, emulator-5554, arm64, Android TV API 34)

Only the sony_API_34 emulator was attached (no physical TV). It ran the
distribution-signed `app.tellygram` with the user's QR login (the QR was
confirmed on the user's phone).

- First attempt from **v1.3.2** with target **v1.3.3**: Check for updates
  showed `Version 1.3.3 is available`; Update → `Building…` → CI job done →
  worker `Result.failure` → `Update failed — The downloaded update failed
  verification.` Root cause: `verifyUpdate` fetched the installed package with
  flags `0`, so `PackageInfo.signatures` was null.
- **v1.3.4** fixes that: signature checks use
  `GET_SIGNING_CERTIFICATES` + `signingInfo.apkContentsSigners` on API 28+ and
  `GET_SIGNATURES` on older releases, with a log line per failed check.
- Final run from **v1.3.4** with target **v1.3.5**: `Version 1.3.5 is
  available` → Update → `Building your APK on GitHub Actions…` (job
  `YBkkfRRGktEuLlbJH8pmGuw-`) → 392s later `Worker result SUCCESS` and
  `Update ready — Version 1.3.5 has been downloaded. Install it now?` →
  Install (REQUEST_INSTALL_PACKAGES granted via `appops set … allow`) →
  system dialog `Do you want to update this app?` → Update → `App installed.`
  → `versionName=1.3.5, versionCode=10305` → OPEN → `AuthorizationStateReady`
  → Check for updates → `You are on the latest version (1.3.5).`

Also observed during the run: GitHub's anonymous releases API is limited to
60 requests/hour per egress IP (`GitHub answered with an error` via
`UpdateCheck.Failed(UpdateFailure.Http)`), and the relay's `/ci/request`
returned `429 {"error":"daily build limit reached"}` after several builds from
one IP. Both need a retry later (or a new egress) — no app state is lost.

Debug builds use package `app.tellygram.debug` so the verifier intentionally
rejects a release `app.tellygram` APK; this flow targets distribution-signed
release builds.

### Silent background update E2E (v1.3.6 → 1.3.7 → 1.3.8)

Both runs on the same emulator (v1.3.6 arm64 build: 41,972,209 B, sha256
`2030b0e6…`, 10306; v1.3.7 target 10307; v1.3.8 target 10308),
distribution-signed, QR login persisted through each update.

- **Foreground, not in Settings** (v1.3.6 → 1.3.7): Check for updates →
  Available → Update. Dialog closed; no `Updating Tellygram` modal; row showed
  `Preparing update in the background…` (CI job `2Uy_u-bcOPqOTdT2alrdzP0u`).
  Pressed Back to Chat. 245s later `Worker result SUCCESS`; the system
  `PackageInstallerActivity` opened directly over Chat (no app Ready dialog).
  Cancel → no immediate re-open (auto-install attempted once per version) →
  Settings → About row showed `Update downloaded — press OK to install` →
  OK → `Do you want to update this app?` → Update → `App installed.` →
  `versionName=1.3.7, versionCode=10307` → OPEN → `AuthorizationStateReady`
  → Check for updates → `You are on the latest version (1.3.7).`
- **App in background at completion** (v1.3.7 → 1.3.8): Update → HOME; CI
  job `fWHczYaTGXySRnnr5buA3LO3`. 392s later `Worker result SUCCESS` and
  `mCurrentFocus` was still `com.google.android.tvlauncher` — no installer
  was started from the background. `adb shell am start -n
  app.tellygram/tv.telegram.ui.MainActivity` brought the task forward and the
  system installer appeared immediately, then Update → installed 1.3.8
  (10308) → OPEN → `AuthorizationStateReady` → Check for updates →
  `You are on the latest version (1.3.8).`

REQUEST_INSTALL_PACKAGES had been granted earlier with
`adb shell appops set app.tellygram REQUEST_INSTALL_PACKAGES allow` and
persisted across the package updates. Not separately exercised end-to-end:
the Failed → retry row (unit-tested) and the player-route deferral.

## Preferred Language / locale audit (2026-12-25)

The picker lists exactly `Language.entries`: English, 简体中文, 繁體中文.
`toBcp47()` maps them to `en`, `zh-CN`, `zh-TW`, and each has a matching resource
folder (`values`, `values-zh-rCN`, `values-zh-rTW`). There is no "follow system"
item — the app always applies one of these three.

Found and fixed:

- Both Chinese string files were missing **35 keys** versus `values`
  (player buttons/error, Check for updates checking/available/failed text, all
  update failure reasons, old progress/ready/dialog strings). After adding
  them every locale has **154** `<string>` entries with zero missing and zero
  extra keys.
- `TopNavBar` had hard-coded `Chat` / `Setting` / `Search`, so they stayed
  English after the switch. They now use string resources; the text focus
  test tags still derive from the stable `topnav-tab-Chat` / `-Setting`
  container tags, not from the localized label.
- `values/strings.xml` had `player_aspect_original` = `原始比例` (Chinese) for
  the English default; corrected to `Original`.
- Remaining hard-coded UI text was moved to resources: ChatsScreen
  back/archive/error/retry, PhotoPreviewScreen Try again/Caption, QrCodeScreen
  QR contentDescription, AudioPlayerScreen retry label.
- Android 13+ per-app language list was not declared. Added
  `android:localeConfig="@xml/locales_config"` with `en`, `zh-CN`, `zh-TW`.
- `SettingsRulesTest` now asserts full string-key parity for both Chinese
  locales and that `locales_config.xml` matches `Language.entries`.

The same flow is now part of the automated regression (`TC-L1`–`TC-L8` in
`scripts/e2e_player_regression.py`), which restores English before the player
checks. E2E on **emulator-5554**, debug build `1.3.8-eb4e2d-dirty`, logged in. Each
step checked both UI text and `adb shell cmd locale get-app-locales
app.tellygram.debug`; every language was then force-stopped and cold-started:

1. start `[en]` → Preferred Language → ✓ on English → pick 简体中文 →
   `[zh-CN]`, top nav 聊天 / 设置, Settings 账户 / 关于 / 偏好语言 / 帮助与支持,
   ✓ moves to 简体中文 → cold start stays `[zh-CN]` (Home: 聊天 / 设置 /
   已归档会话).
2. pick 繁體中文 → `[zh-TW]`, top nav 聊天 / 設定, Settings 帳戶 / 關於 /
   偏好語言 / 幫助與支援, ✓ moves to 繁體中文 → cold start stays `[zh-TW]`
   (Home: 已封存對話).
3. pick English → `[en]`, UI returns to Chat / Setting / Accounts / About →
   ✓ moves to English → cold start stays `[en]` (Home: Archived Chats).
