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
