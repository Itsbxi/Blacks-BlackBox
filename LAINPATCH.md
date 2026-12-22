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
