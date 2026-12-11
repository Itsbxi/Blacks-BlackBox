# Manual testing

## T1: ART method hooking

The instrumentation test requires a supported Android device or emulator (API 21-37, `arm64-v8a` or `armeabi-v7a`):

1. Connect the device and run `./gradlew :Bcore:connectedDebugAndroidTest`.
2. Confirm `HookBackendInstrumentedTest.interceptsAndUnhooksAnArtMethod` passes.
3. Confirm the test process loads `libblackbox.so`, `liblsplant.so`, and `libc++_shared.so`.

The test has been compiled but could not be run in this environment because no device is attached.

## T3: legacy Xposed API

On a supported device or emulator:

1. Run `./gradlew :Bcore:connectedDebugAndroidTest`.
2. Confirm `HookBackendInstrumentedTest.legacyBridgeHooksAndUnhooksAnArtMethod` passes.
3. Install a legacy sample module implementing `IXposedHookZygoteInit` and `IXposedHookLoadPackage`; confirm both callbacks run and a hook registered during the callback intercepts the target method.

`initZygote` is an embedded compatibility callback, invoked once per module, virtual user, and process. It does not run in Android's host Zygote, and `startsSystemServer` is always false. The selected LSPlant backend currently supports method hooks only; constructor hooks fail explicitly.

## T4: module failure isolation

On a supported device, install two scoped test modules: one that throws from a lifecycle callback and another that loads normally. Confirm the healthy module still receives callbacks, the failing module's status and reason appear in the module list, and three failures disable it. Re-enable the failing module in the UI and confirm its counter resets before retrying.

## T5a: virtual-root Binder state

On a supported device, enable and disable virtual root for an app while that app is running in a separate process. Confirm the process receives the Binder callback, updates its cached state and native flag immediately, and that relaunching the app reads the persisted value from the system service.

## T5b: module-state Binder service

On a supported device:

1. Import a module, change its enabled state and scopes, then force-stop and relaunch the manager; confirm the values persist.
2. Load a test module that fails during initialization three times; confirm the service records the failure reason and disables the module.
3. Generate module log entries, remove a module, and confirm its metadata/scopes are removed while the activation log remains available.
4. With the manager and a target app in separate processes, change a module scope and confirm the target process observes the service-backed state on its next module load.

`ModuleManager` and `VirtualRootManager` should not read manager state directly from `SharedPreferences`; persistence is accessed through the system Binder services.

## T6: native execve virtual-root flag

On a supported device, run a virtual app process with virtual root disabled, then enable it while the process remains alive. Confirm the Java setting update reaches the native atomic flag and subsequent `su` exec attempts use the shim. Disable virtual root again and confirm subsequent `su` exec attempts fail with `EPERM` rather than reaching a host `su` binary. Also relaunch the process with virtual root enabled and confirm the startup state is applied before the first exec attempt.

## T7: virtual su command behavior

Run the native parser tests with:

```sh
g++ -std=c++20 -I Bcore/src/main/cpp Bcore/src/test/cpp/VirtualSuCommandTest.cpp -o /tmp/VirtualSuCommandTest
/tmp/VirtualSuCommandTest
```

On a supported device, try `su -c id`, `su root -c id`, `su -V`, `su --mount-master -c id`, and an unsupported option. Confirm command status is preserved, unsupported input exits with status 2, and `id` reports the invoking app process UID rather than UID 0. With virtual root disabled, confirm `su` fails with `EPERM`; it must not fall through to a host `su` binary. The shim accepts the user argument and `--mount-master` for compatibility but does not change UID or mount namespaces. Android `Os.execve` and `Os.execv` both reach the native `execve` hook through Bionic, so OsStub does not implement a second su shim.

## T8: virtual su grants and prompt

On a supported device, keep the existing per-app virtual-root toggle disabled and run a test app that invokes `su -c id` through `Runtime.exec` or `ProcessBuilder.start`. Confirm a prompt appears, and that Deny blocks the command, Allow once authorizes only the request, timed grants expire, and Always allow persists for that user/package. Leave the prompt unanswered and confirm it denies after 30 seconds. Repeat after explicitly saving Deny and confirm no prompt appears.

Try the same command through Android `Os.execve`/`Os.execv` and confirm it follows the same grant flow. A direct native `execve` is not promptable and remains denied while the legacy per-app virtual-root toggle is off. Confirm the audit log records decisions with truncated commands and retains no more than 200 entries. Enable notify-on-su, grant notification permission on Android 13+, and confirm authorization events produce a notification; revoke notification permission and confirm the app logs the unavailable notification rather than breaking authorization.

## T9: superuser manager

On a supported device, open Superuser and confirm search matches labels and package names; Granted, Denied, and Recent filters show the matching virtual apps. Open an app's details and confirm its grant state and recent request log, then revoke access and confirm the app moves to Denied. Confirm system apps/stubs and imported module APKs are hidden, and that loading the list does not block the UI. The screen must state that virtual apps share the host UID and a grant does not provide isolation.

## T10: Modern LSPosed module manager

On a supported device, import a valid module APK and confirm progress is shown; try APKs missing `module.prop`, both supported entry-list formats, or valid `scope.list` package names and confirm import fails with an actionable error. Configure scope for apps in multiple virtual users, restart a selected app, and confirm the module takes effect on its next launch. Filter activation logs, copy the filtered text, and export it. Export settings to JSON, change module enable/scope values, restore the file, and confirm settings return; module APKs must already be imported because JSON backups contain settings only.
