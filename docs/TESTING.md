# Manual testing

## T1: ART method hooking

The instrumentation test requires a supported Android device or emulator (API 21-37, `arm64-v8a` or `armeabi-v7a`):

1. Connect the device and run `./gradlew :Bcore:connectedDebugAndroidTest`.
2. Confirm `HookBackendInstrumentedTest.interceptsAndUnhooksAnArtMethod` passes.
3. Confirm the test process loads `libblackbox.so`, `liblsplant.so`, and `libc++_shared.so`.

The test has been compiled but could not be run in this environment because no device is attached.
