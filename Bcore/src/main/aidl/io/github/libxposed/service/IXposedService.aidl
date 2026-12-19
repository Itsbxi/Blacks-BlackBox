package io.github.libxposed.service;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import io.github.libxposed.service.HookedProcess;
import io.github.libxposed.service.IHotReloadCallback;
import io.github.libxposed.service.IXposedScopeCallback;

// Mirrors upstream libxposed/service IXposedService.aidl (API 102) so the
// generated Stub speaks the exact wire protocol module apps expect.
interface IXposedService {
    const String AUTHORITY_SUFFIX = ".XposedService";
    const String SEND_BINDER = "SendBinder";
    const int API_101 = 101;
    const int API_102 = 102;
    const int LIB_API = API_102;
    const long PROP_CAP_SYSTEM = 1L;
    const long PROP_CAP_REMOTE = 1L << 1;
    const long PROP_RT_API_PROTECTION = 1L << 2;
    const int HOT_RELOAD_SUCCEEDED = 0;
    const int HOT_RELOAD_FAILED = 1;
    const int HOT_RELOAD_UNSUPPORTED = 2;
    const int HOT_RELOAD_IN_PROGRESS = 3;
    const int HOT_RELOAD_PROCESS_DIED = 4;

    int getApiVersion() = 1;
    String getFrameworkName() = 2;
    String getFrameworkVersion() = 3;
    long getFrameworkVersionCode() = 4;
    long getFrameworkProperties() = 5;

    List<String> getScope() = 10;
    oneway void requestScope(in List<String> packages, IXposedScopeCallback callback) = 11;
    void removeScope(in List<String> packages) = 12;
    List<HookedProcess> getRunningTargets() = 13;
    void hotReloadModule(long targetId, in Bundle data, IHotReloadCallback callback) = 14;

    Bundle requestRemotePreferences(String group) = 20;
    void updateRemotePreferences(String group, in Bundle diff) = 21;
    void deleteRemotePreferences(String group) = 22;

    String[] listRemoteFiles() = 30;
    ParcelFileDescriptor openRemoteFile(String name) = 31;
    boolean deleteRemoteFile(String name) = 32;
}
