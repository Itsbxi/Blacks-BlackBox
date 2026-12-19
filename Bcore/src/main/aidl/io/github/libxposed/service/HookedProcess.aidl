package io.github.libxposed.service;

parcelable HookedProcess {
    const int TARGET_STATE_UP_TO_DATE = 0;
    const int TARGET_STATE_STALE = 1;
    const int TARGET_STATE_RELOADING = 2;
    const int TARGET_STATE_FAILED = 3;

    long targetId;
    int uid;
    int pid;
    String processName;
    int state;
    long loadedVersionCode;
}
