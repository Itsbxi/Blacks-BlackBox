T1 DONE — XposedInterface.hook() delegates to LSPlant 6.4; Java, native, APK packaging, and instrumentation-test compilation pass. Device test pending (see docs/TESTING.md).
T2 DONE — API 101/102 hook-builder bridge, API-compiled sample module, and module/package-ready callbacks are wired; instrumentation test compiles (device execution remains pending).
T3 DONE — Legacy bridge, hook helpers, and embedded zygote-init mapping compile; method-hook instrumentation test is compiled but needs a device. LSPlant constructor hooks remain unsupported (explicit failure).
T4 DONE — Lifecycle and runtime-hook failures are isolated, counted, and auto-disable modules after 3 failures; UI shows status/reason. Counter tests pass; multi-module device check pending.
T5 DONE (device test pending) — T5a moved virtual-root state into a Binder service with client cache and invalidation; T5b moved module metadata, scopes, failure state, and logs behind a Binder service. App-process manager reads no longer use SharedPreferences. See docs/TESTING.md.
T6 DONE (device test pending) — `new_execve` checks the `su` path before loading the native atomic virtual-root flag; it no longer calls JNI, Java, or `BoxCore`. NDK builds pass for arm64-v8a and armeabi-v7a. See docs/TESTING.md.
T7 DONE (device test pending) — The native execve hook is the sole su command shim; OsStub retains UID/stat and path hooks but no longer rewrites su commands. Native parser tests pass, disabled su is blocked with EPERM, and the shim never changes the app UID. See docs/TESTING.md.
T8 TODO — Per-user/package grant policy, prompt, audit log, and expiry tests are missing.
T9 PARTIAL — Basic per-app virtual-root toggles exist; search, filters, details, revoke, and recent-log UI are incomplete.
T10 PARTIAL — Import validation, off-main-thread loading, scopes, and failure display have partial implementations; logs, backup/restore, and restart-app workflows remain incomplete.
