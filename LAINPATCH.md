# LainPatch — runtime patch files

Branch: `feat/lainpatch-runtime` (merge into `main` when the feature is finished and tested on device).

## What it does

Long-press a cloned app → **Patch**. The **Universal Patches** section has built-in one-tap patches that work on any app (Remove Ads, Remove Tracking, Allow Screenshots, Block Vibration, Keep Screen On); the apply log reports how many SDK hooks actually landed. Below that, **Patch Files** → **Add patch file**. Pick any
patch file you already have:

- an APK Editor patch pack (`.zip` containing `patch.txt` + resource files), or
- a plain `patch.txt`.

The patch is assigned to that one app (per virtual user). At launch it is
applied **inside the guest process**, GameGuardian-style: the guest APK file
is never modified, rebuilt, zipaligned or re-signed. Disable/delete the
patch and restart the clone to revert completely.

Patches require **Virtual Root** for the app; adding a patch enables it
automatically. Guests without patches keep the baseline startup path.

The patch manager shows each patch's rule/unsupported/error counts and the
**last apply log** (also in logcat under tag `LainPatch`), so it is always
visible exactly what applied and what did not.

## What translates to runtime, and what does not

APK Editor applies patches by decoding the APK, editing smali/resources and
rebuilding. A runtime overlay cannot do everything a rebuild can, so rules
are translated where possible and reported where not — never silently
dropped.

| APK Editor rule | Runtime behaviour |
| --- | --- |
| `[MATCH_REPLACE]` stubbing a whole method to a constant (`const`/`const-string` + return, or `return-void`) in a `smali/.../*.smali` target | ✅ Method hook returning that constant |
| `[ADD_FILES]` with a `.dex` source | ✅ Dex prepended to the guest classloader |
| `[EXECUTE_DEX]` | ✅ Script dex loaded (guest classloader as parent), `MAIN_CLASS.ENTRANCE(String, String, String, String)` called with package, source dir, data dir, `PARAM` |
| `[MATCH_REPLACE]` arbitrary smali rewrites | ✅ Dex overlay (phase 2): targeted classes disassembled, edited, assembled into a small overlay dex prepended before `makeApplication`; guest APK untouched |
| `[MATCH_REPLACE]` manifest rewrites | ✅ Rules run on the decoded binary manifest (empty elements self-closing, `.` does not cross lines in regex rules, literal blocks match indentation-insensitively); added/removed activities, launcher changes and activity `<meta-data>` are merged into the virtual package manager. Resource/asset text rewrites go to the overlay assets zip |
| `[ADD_FILES]` any file / zip extract, `[MERGE]` zip | ✅ Phase 3: dex/smali/native-lib injection, other entries via overlay assets zip (`addAssetPath`) |
| `[REMOVE_FILES]` | ⚠️ Phase 3 best effort: empty shadow entry in overlay assets zip; smali class removal skipped/logged |
| `[MATCH_ASSIGN]`, `[MATCH_GOTO]`, `[GOTO]`, `[DUMMY]` | ✅ Phase 3: ordered script execution with variables and branching |
| `[PACKAGE]` | ✅ Package, `*`, or comma-separated list; mismatched patches are rejected on import |
| `[AUTHOR]`, `[MIN_ENGINE_VER]` | ✅ Parsed/shown |

## Hand-written one-line rules

For patches written for LainBox, `[MATCH_REPLACE]` blocks are not required.
One rule per line (headerless or under `[MATCH_REPLACE]`):

```txt
[AUTHOR]
you
[PACKAGE]
com.example.app

return com.example.License#isPremium()Z = true
return com.example.Config#getCoins()I = 9999
nop    com.example.Ads#show()V
arg    com.example.Player#setSpeed(F)V 0 = 2.0
field  com.example.Flags#DEBUG:Z = true
freeze com.example.Game#coins:I = 9999
```

- `return` — hook the method to always return the value.
- `nop` — hook the method to do nothing / return the default.
- `arg` — replace argument *index* on every call, then run the original.
- `field` — set a static field once at launch.
- `freeze` — set a static field and re-apply it every 500 ms
  (GameGuardian freeze).

## Phase 4 swap/hook rules

```txt
addfile extra.dat -> assets/extra.dat
callswap com.example.Ads#show()V -> com.example.Noop#nothing()V
keyswap "is_premium" -> "premium_unlocked"
fieldswap com.example.Flags#FREE:Z <-> com.example.Flags#PRO:Z
starthook com.example.App#onCreate()V
starthook com.example.License#check()Z = return true
```

Block forms also work: `[ADD_FILE]`, `[CALL_SWAP]`, `[KEY_SWAP]`,
`[FIELD_SWAP]`, `[START_HOOK]` with `FROM:`/`TO:` (or `TARGET:`/
`ACTION:` for start hook, `SOURCE:`/`TARGET:` for add file).

- **Add file** — same engine as `ADD_FILES` (dex/smali/lib/assets).
- **Call swap** — calls to the source method execute the target
  method instead (same arguments; instance targets need a compatible
  receiver).
- **Key swap** — SharedPreferences and HashMap key lookups for the
  old key are redirected to the new key.
- **Field swap** — two static fields exchange values at launch.
- **Start hook** — hook a method's entry: log first fire, optionally
  `= nop` or `= return <value>`; without an action the original runs.

Types use JVM descriptors (`Z B C S I J F D V`, `Ljava/lang/String;`, `[I`).
Values: `true`/`false`, `null`, integers (decimal or `0x…`), decimals,
`"strings"`.

## Storage

```
<host files>/lainpatch/<userId>/<package>/<patchId>/
    patch.txt
    meta.properties
    files/            extra files from the .zip pack
<host files>/lainpatch/<userId>/<package>/apply.log
```

Import limits: `patch.txt` ≤ 1 MB, whole pack ≤ 20 MB. Zip entries are
extracted with zip-slip protection.

## Code map

- `Bcore/.../core/patch/LainPatch.java` — patch.txt parser + smali-stub
  translation to runtime rules.
- `Bcore/.../core/patch/PatchStore.java` — import/list/enable/delete/log.
- `Bcore/.../core/patch/RuntimePatchEngine.java` — launch-time application
  via the existing LSPlant `ModuleXposedInterface` (same path as Toki),
  gated on Virtual Root.
- `app/.../view/patch/PatchManagerActivity.kt` — per-app UI, opened from
  the long-press app menu (**Patch Files**).
- Wiring: `BlackBoxLoader.beforeApplicationOnCreate` →
  `RuntimePatchEngine.installIfEnabled(...)`.

## Known limits / next phases

1. Dex overlay disassembles whole guest dex files containing targeted
   classes on first launch (cached afterwards), so first launch of a
   large app with overlay rules can be slow.
2. `field`/`freeze` only cover static fields in v1.
3. Compiled `res/**/*.xml` (layouts, drawables, menus) and simple
   `res/values` entries (string/color/dimen/bool/integer/fraction)
   are edited in engine v17: binary AXML is decoded, edited and
   re-encoded, and a generated overlay `resources.arsc` in the
   overlay zip redefines the edited entry IDs (same package/type/
   entry/config) so guest Resources serves the edited file/value
   via addAssetPath. Limits: brand-new resources cannot be created
   (no ID to allocate; added res files only replace existing
   paths), complex values (styles, arrays, plurals, attr formats)
   are reported and left untouched, direct `resources.arsc`
   targets are not supported, and overlay precedence depends on
   AssetManager ordering (later asset path wins). Overlay caches
   are keyed by engine version, so engine changes rebuild instead
   of reusing a stale overlay.
4. Not yet device-tested; CI build + on-device test with a real patch
   pack are required before merging to `main`.


## Signing (debug builds)

Debug builds use a fixed, public debug keystore
(`app/src/main/signing/lainbox-debug.p12.b64`, password `android`), so
CI builds install over each other and keep clones/settings. Switching
to it from an older CI build needs one last uninstall (which wipes
clones/settings). Never use this key for a release build.

## Hot-updatable engine + Engine Editor

The patch engine (overlay builder, runtime hooks, parser, needs,
manifest generation, universal-patch execution) ships both bundled
in the APK and as a standalone `lainpatch-engine-v<N>.dex`
(+ `.sha256`) GitHub release asset built by
`:Bcore:buildPatchEngineDex`. In the Patch screen, **Patch Engine**
shows the active engine version/source, a manual **Check for
engine update** button, and an auto-update toggle (daily check on
Patch screen open). A newer verified dex downloads to
`files/lainpatch-engine/`, loads child-first over the bundled
engine, and applies on the next overlay build / guest launch;
hash/load/linkage failures roll back to the bundled engine.
Changing the stable host interface (`PatchEngine` /
`PatchEngineUpdater`), the Patch UI, or non-patch app code still
needs an APK; engine-only fixes do not.

**Engine Editor** (Patch screen → Engine Editor) edits, with
monospace syntax highlighting, validate/save-apply/reset and
export/import:

- the **engine script** (`engine-script.txt`): JS-like rules that
  really drive the engine — `set regexTimeoutMs …;`,
  `when package contains "vpn" { matchReplace(...);
  returnConst("com.example.License#isPremium()Z", true);
  nop(...); setField(...); freeze(...); setArg(...);
  enableUniversal("remove_ads"); disableUniversal(...); }` —
  read fresh on every overlay build / guest launch; and
- each imported **patch.txt** for the app.

Reset restores the bundled script template and drops any
downloaded engine dex.

## Missing files: Add file option

When a patch needs a file that is not there, the Patch screen
preview shows an **➕ Add file** button instead of the step just
skipping (engine v21):

- **Missing source** — the pack lacks a file a step references
  (e.g. `[ADD_FILES] SOURCE: frSplash.png` with no frSplash.png
  in the zip, a missing MERGE zip or EXECUTE_DEX dex). Pick the
  file and it is stored in the pack under that exact source
  name, so the existing step works unchanged.
- **Missing target** — the guest has no such target file/class
  (concrete smali class, assets/res entry, or manifest activity
  class; checked against the guest APK in the preview). Pick the
  file and it is added to the pack plus an `[ADD_FILES]` step
  supplying that target. A target already supplied by an
  ADD_FILES step in the same patch counts as supplied, not
  missing. Wildcard targets and brand-new res paths (no arsc ID)
  cannot be fixed this way.

After adding, build the overlay / relaunch; the overlay cache
key covers pack files, so the new file is picked up.

## Full engine control, Lucky Patcher-style universals, Morphe/ReVanced (engine v22)

**Engine Editor = full editable engine surface.** The engine script
now covers everything the engine lets you steer, hot-applied on the
next overlay build / guest launch (no APK): engine config
(`set regexTimeoutMs …`), **needs control**
(`set needsDetection on/off; set skipMissingSteps on/off;
set strictNeeds on/off;`), per-app rules (`when package … {
matchReplace / manifestReplace / addFile / addSmali / returnConst /
nop / setField / freeze / setArg / enableUniversal … }`), and
**custom universal patch definitions**:

```
universal "my_patch" "My Patch" {
  description "What it does";
  needsClass "com.example.Sdk";
  hookNop "com.example.Ads#show";
  hookReturn "com.example.License#isValid" true;
  matchReplace("smali*/*.smali", "const/4 v0, 0x0", "const/4 v0, 0x1");
  manifestReplace("android:allowBackup=\"false\"",
      "android:allowBackup=\"true\"");
  addFile("assets/lainbox/my.txt", "hello\n");
  addSmali("smali/com/example/Helper.smali", ".class …");
}
```

Custom universals appear in the Universal Patches list with a toggle
(needs the v22 APK once for the UI row; `enableUniversal("my_patch")`
in the script works hot). Their overlay actions become declared
needs, checked against the guest like built-ins. Honest limit: true
Java engine source cannot compile on-device — it lives in the repo
(`Bcore/.../core/patch`) and ships as the hot-updatable engine dex
(Check for engine update); the editor's "Engine source info" button
says the same in-app.

**New built-in universal patches** (Lucky Patcher-style generic
patterns, opt-in per clone, Virtual Root gated, logged):
Remove License Check (Play LVL policy `allowAccess` → true, Pairip
license client), Remove Signature Check (`Signature.verify` /
`MessageDigest.isEqual` → true; opt-in, can affect crypto
comparisons), Hide Root (RootBeer/root-detection → false),
Emulate Purchases (BillingClient `launchBillingFlow` returns a fake
OK `BillingResult` for local testing), Disable Certificate Pinning
(OkHttp `CertificatePinner.check`, TrustManager checks nopped),
Allow Backup + Debuggable (manifest overlay needs), Remove
Integrity Check (Play Integrity / SafetyNet entry points). Toggle
rows need the v22 APK; `enableUniversal("remove_license_check")`
etc. in the engine script works via hot update alone.

**Morphe (.mpp) / ReVanced (.rvp) bundles** import from Add patch
file (and Engine Editor Import): metadata (`patches.json` /
`patches-list.json`) is read, declared patches and compatible
packages are listed, and the original bundle is kept in the patch
pack. At overlay-build time the embedded Morphe Patcher engine
(`io.github.morpheapp:morphe-patcher:2.9.1`, Maven Central,
GPL-3.0 + Section 7 branding conditions, see
`THIRD_PARTY_NOTICES.md`) runs the selected compiled patches
(Patch screen checkboxes; none checked = bundle defaults) against
the guest base APK on-device under ART (Morphe Manager's fallback
mode; its default embedded HotSpot JVM is not shipped). Patched
dex is injected ahead of the guest classloader, patched resources
(`resources.arsc` + `res/`/`assets/`) join the overlay zip, and a
changed manifest is diffed into the virtual package manager — no
APK rebuild or re-sign, guest APK untouched. Progress, per-patch
OK/FAILED, and heap size log to the overlay log; cancel/deadline
and heap/size guards refuse early instead of OOM-crashing, and any
engine failure falls back to the bundle's declarative steps
(extension dexes, bundled res/assets) with the reason logged,
never faked as success. Split guests merge base+splits before
patching; the manifest diff reads the original from `base.apk`
inside the staged modules and a diff failure no longer discards
the patched dex/resources. Dependencies of picked patches are
added explicitly, the bundle's target version(s) log before the
run, and an output check logs whether extension/settings-hook
classes landed in the patched dex. In-app settings pages (e.g.
Metra settings inside TikTok from
icysymmetra/tiktok-patches-for-morphe, target TikTok 48.1.3)
come from the bundle's default-on `Settings` patch: leave no
patches checked for defaults, or check `Settings` too — picking
feature patches alone drops the settings page, and the log warns
when that happens. Limits: deleted resource entries can only be shadowed,
and heavy bundles may still OOM under ART — use Build overlay now
from the Patch screen so progress/cancel are visible. ReVanced's
patcher is GitHub-Packages-only (token required), so Morphe's fork
is the embedded one; .rvp bundles run through it too. Bundles over
the 20 MB pack cap are rejected.

**Patch Bundle Registry** (https://github.com/Jman-Github/Patch-Bundle-Registry,
catalog https://patch-bundles.jmancentral.com): the Patch screen has a
**Patch Bundle Registry** section — Browse lists Morphe/ReVanced bundles
the registry records as compatible with the clone's package (optional
search term, newest per source, source repo + metadata status shown),
and **Download + import** fetches the .mpp/.rvp from the publisher URL
the registry records (https only, 20 MB cap, sha256 checked against the
registry `file_hash`) and imports it through the Morphe/ReVanced importer
above. Provenance (source, release, download URL, hash) is written to
`registry-source.txt` next to the imported patch. The registry catalog
is Unlicense and stores metadata only; bundle binaries and licenses
remain their publishers'. UI section needs the v22 APK once.


## Discovery UI + download progress (engine v24)

Discovery matches the registry manager photo: top bar (back,
refresh, filter, catalog, GitHub), rounded dark cards, globe
header card, segmented Bundles/Apps pill with filter-clear and
collapse, outlined Source/Bundle type/Bundle version chips,
outlined rounded Search packages / Search bundles boxes, channel
chips (All / ✓ Latest blue / Release / Pre-release), and bundle
cards. Registry loading and each bundle download show a live
horizontal progress bar with percent and MB (indeterminate when
the server sends no length) plus Cancel.

## Corrupted patch auto-repair (engine v26)

A saved `patch.txt` that is binary (old zip-as-text imports) no
longer fails the whole script. On load it is regenerated from the
pack/bundle bytes themselves or the stored original bundle in
`files/` (declared Morphe patch names are re-read from bundle
metadata — `patches-list.json` `packageName` shape included — or
derived from compiled patch class names, then replaced with the
Morphe loader's real names on the Patch screen). The corrupt
original is quarantined as `patch.txt.corrupt-*`, never deleted.
If nothing can regenerate it, a safe placeholder is written, the
patch is skipped with a **Re-import patch file** button on the
Patch screen, and other patches/universals still apply.

## Morphe smali fork + cache retry (engine v31)

LainPatch and the embedded Morphe Patcher share **Morphe's smali
fork** (`com.github.MorpheApp.smali:*:a68ae1212f`, the version
morphe-patcher 2.9.1 depends on), not upstream smali 3.0.9.
Morphe Patcher calls fork-only dexlib2 APIs
(`DexBackedDexFile(Opcodes, ByteBuffer)`); forcing upstream made
every compiled bundle fail with `NoSuchMethodError`. Keep the fork
version in lockstep when updating morphe-patcher.

**Build overlay now always rebuilds** instead of replaying the
cached overlay, so a cached `Morphe FAILED` result can be retried
after a fix/update. Guest launches still use the cache (a failing
bundle does not re-merge splits on every launch) and log a hint
when the cached build had a failure. Note a bundle only patches
its target app version (e.g. TikTok 46.2.3); on a different guest
version expect fingerprint failures even when the engine runs.

## Send logs

Patch screen → **Send logs**: collects apply/overlay logs, per-patch
meta/patch.txt/selection/registry source, universal toggles, engine
script, recorded crash stack traces, a filtered logcat tail, and
device/build/engine/guest info into one zip (secrets/tokens
redacted). Buttons: share zip (e.g. to Muse on WhatsApp), copy,
export zip, GitHub issue draft (prefilled; you review/submit and
attach the zip), or upload once to your own https endpoint after an
explicit consent dialog. Nothing is ever uploaded automatically.


## Morphe memory (engine v32)

Morphe runs in a dedicated `:patch` process with `largeHeap`
(fresh heap, isolated from UI/guest, killed after each run so
retained dex classes are freed; an OOM there is reported and
falls back instead of crashing the host). Bundle filtering,
patched-dex diagnostics, and overlay resource entries are
streamed/file-backed, never read whole into RAM. Unselected
bundle patches are released before the run, GC points run when
free heap is tight, and the merged base+splits guest APK is
cached by module fingerprint so retries skip the merge.

## Engine v33
- Crash/timeout markers record engine+time+reason; one automatic overlay rebuild retry per cache+engine instead of permanent SKIPPED/unpatched; guards cleared after successful build (incl. Morphe) and on explicit rebuild.
- AppInstrumentation no longer wraps the Application base context (wrapper leaked as getApplicationContext(), TikTok InitPushTask ClassCastException first-boot crash).

## Gallery + cloned VPN (build after 105)
- Gallery (ideas from Fossify/Aves): search, Photos/Videos/Favorites filter, albums by bucket, sort, favorites, long-press multi-select with share/export-to-phone/delete, import picker, async cached thumbnails with EXIF rotation, viewer prev/next + swipe, pinch/double-tap zoom, details, export, share inside/outside, delete confirm + advance.
- Cloned VPN: guest VPN app establishes a real TUN via host UID identity (VpnCommonProxy sanitizes allowed/disallowed packages: clones map to host, non-real packages dropped). No allowed-apps = whole phone routed through clone; per-app mode = only LainBox UID. Host stub never establishes (no blackhole). One VPN at a time; consent names LainBox Virtual; always-on restart of the stub is not supported (connect inside clone). Settings toggle pre-grants consent, works on Android 14+.

## Morphe Patcher 2.9.1 (engine v37)
- Embedded Morphe Patcher updated 2.9.0 -> 2.9.1 (latest stable
  upstream, 2026-12-20), so bundles built against patcher 2.9.1
  load: e.g. HushFeed v0.90.0 for TikTok 48.3.3
  (com.zhiliaoapp.musically), which needs Manager 2.12.0 /
  patcher 2.9.1. Log line now reads `Morphe Patcher 2.9.1 (ART)`.
- Transitives checked against upstream v2.9.1: smali fork stays
  `a68ae1212f` (unchanged), Kotlin stays 2.4.21 and
  kotlinx-coroutines 1.10.2 (unchanged), so the forced single
  smali/jcommander/Gson stack and the Kotlin plugin need no bump.
  ARSCLib and other patcher transitives update via the POM.
- Needs the new APK once (embedded engine is APK-side; the v37
  engine dex alone cannot update it). Engine bump invalidates
  cached overlays, so the next launch/Build overlay rebuilds.

## Patch-process bind deadlock (engine v39)
- Root cause of v38 in-guest "bind timed out": guest overlay builds
  run on the guest main thread (bindApplication), but
  Context.bindService delivered onServiceConnected on the main
  looper, which could never run while the build awaited the
  connect latch. The :patch process started; the callback starved.
  Fix: bind with the API 26+ Handler overload delivering the
  callback on the reply thread, explicit host component (guest
  context package is the guest's), and the IActivityManagerProxy
  host bypass matches PatchProcessService by class name and
  rewrites the component to the host package.
- Transient Morphe failures (patch process unavailable / bind
  timed out) are no longer cached as a completed overlay: no
  done.marker, build-failed.marker instead, so the next launch
  gets the one automatic retry and Build overlay now (host)
  rebuilds immediately. Declarative fallback still applies for
  that launch. Engine v39 invalidates the v38 cached failure.

## Deferred Morphe build + foreground patch process (engine v40)
- HushFeed v0.90.0 (6 selected patches) on TikTok 48.3.3 still
  died mid-build on v39: building.marker at 12:17:09, retry
  marker 35s later, then SKIPPED after the one retry; exported
  logcat/overlay.log held only the skip (the crashed build log
  was overwritten), heap free 4MB in the running guest.
- Root cause: a Morphe cache-miss build ran synchronously on the
  guest main thread during bindApplication (90s apply budget);
  Android ANR-kills the guest process long before that, leaving
  building.marker, and the retry dies identically. Fix: guest
  launch with a Morphe bundle and no ready cache launches
  unpatched once and builds in a background thread (heavy work
  in :patch, 15-minute build budget, log flushed to overlay.log);
  relaunch applies the completed cache. Build overlay now (host)
  unchanged.
- PatchProcessService is now a foreground service (notification
  "Building Morphe overlay...") so LMK does not kill the bound
  background :patch process mid-run; FGS refusal falls back to
  bound-only. Runner adds binder linkToDeath and a 5-minute
  log/progress heartbeat so a dead/wedged patch process fails
  cleanly instead of hanging behind building.marker.
- Merged base+splits APK cache moved from per-selection outputDir
  to appDir/morphe-merged (module fingerprint still guards guest
  changes): changing patch selection no longer re-merges 462MB.
- A SKIPPED launch no longer erases the crashed build's log: it
  is preserved as overlay-crashed.log and included in Send logs.
- Engine v40 invalidates the v39 crash/skip state. Needs new APK
  once (foreground service + runner are APK-side).

## Foreground notification fix + death reason (engine v41)
- 2026-12-26 TikTok/HushFeed log (build-129, engine v40):
  :patch died <1s after bind, heap ~504MB free, logcat
  RemoteServiceException CannotPostForegroundServiceNotificationException
  "Bad notification for startForeground"; overlay.log misreported
  "Morphe FAILED: OutOfMemoryError: patch process died (likely OOM)".
- Root cause: BlackBox hooks the notification manager in every
  BAppClient process, and :patch is classified BAppClient. The
  virtual BNotificationManagerService drops createNotificationChannel
  for a pid with no guest ProcessRecord, so channel "lainpatch-patch"
  never existed in the real system; startForeground's notification
  was therefore bad and Android killed the process asynchronously
  (not catchable at the call site).
- Fix: INotificationManagerProxy delegates host-own processes
  (main, :patch) to the real notification manager for channel
  create/get/delete, groups, enqueue and cancel. PatchProcessService
  preflights channel existence + own small icon
  (ic_lainpatch_notification, NotificationCompat, ongoing, category
  service) and runs bound-only if preflight fails; manifest declares
  foregroundServiceType=specialUse + FOREGROUND_SERVICE_SPECIAL_USE.
- Death reason: service acks MSG_STARTED before running; binder
  death before ack / <10s is reported as startup death (not OOM,
  likely FGS/notification or early crash), death well into a run as
  cause-unknown possible OOM/LMK with elapsed + last log line.
  OutOfMemoryError is now only a real OOM reported by the service.
  "patch process died" joins the transient-failure list (not cached).
- Engine v41 invalidates the v40 declarative-fallback cache.
  Needs new APK once (service/proxy/runner are APK-side).

## Overlay launch gate (engine v42)
- A guest with overlay patches no longer launches unpatched
  while its overlay builds (replaces the v40 deferred launch).
  BlackBoxCore.startActivity — app list, shortcut, Patch screen,
  gallery, redirects — checks the gate off the main thread:
  cache ready launches normally; cache miss starts the build in
  the host process and shows OverlayGateActivity ("can't open
  yet", live 0-100% progress from overlay-progress.txt, Close /
  Cancel build) instead of launching.
- When the build finishes the popup switches to "Overlay
  finished" with Launch now (original tapped intent preserved);
  if closed, completion reopens the popup (singleTop) and posts
  a notification as background-start fallback. Failure shows
  Retry build / Close, never a silent unpatched launch.
- Bypass paths (guest binds via service/provider/notification
  with no finished cache) show the same popup and stop the guest
  process instead of launching unpatched.
- Engine v42 invalidates v41 caches. Needs new APK once (gate
  activity + BlackBoxCore interception are APK-side); the new
  PatchEngine gate methods are default methods so older
  downloaded engines keep launching as before.
- Stuck-at-100% fix (build-148 screenshot, still engine v42 so
  finished caches stay valid): the gate build thread saw its
  own GATE_BUILDS entry when re-checking state after buildOnly
  and waited on itself forever. It now identifies itself via a
  ThreadLocal and falls through to lock/marker checks; progress
  "done" + done.marker also counts as ready. The popup polls
  gate state every 750ms (guarded) and treats terminal progress
  as authoritative, switching to finished + success sound +
  Launch now instead of sitting on "100% complete".
