



#include "RuntimeHook.h"
#include "BoxCore.h"
#include "Hook/VirtualSuCommand.h"
#include "Dobby/dobby.h"
#include "xdl.h"
#include <errno.h>
#include <string.h>
#include <vector>

typedef int (*execve_t)(const char *, char *const[], char *const[]);
static execve_t orig_execve = nullptr;
static void *libcHandle = nullptr;

static bool isSuPath(const char *path) {
    if (path == nullptr) return false;
    const char *base = strrchr(path, '/');
    return strcmp(base == nullptr ? path : base + 1, "su") == 0;
}

static int new_execve(const char *filename, char *const argv[], char *const envp[]) {
    const bool suPath = isSuPath(filename) || (argv != nullptr && isSuPath(argv[0]));
    if (suPath) {
        if (!virtualRootEnabled.load(std::memory_order_acquire)) {
            errno = EPERM;
            return -1;
        }
        if (virtualRootOnce.exchange(false, std::memory_order_acq_rel)) {
            virtualRootEnabled.store(false, std::memory_order_release);
        }
        std::vector<std::string> parsedArguments =
                blackbox::virtualroot::makeSuShellArguments(argv);
        std::vector<char *> shellArgs;
        shellArgs.reserve(parsedArguments.size() + 1);
        for (std::string &argument : parsedArguments) {
            shellArgs.push_back(const_cast<char *>(argument.c_str()));
        }
        shellArgs.push_back(nullptr);
        return orig_execve == nullptr
                ? (errno = ENOSYS, -1)
                : orig_execve("/system/bin/sh", shellArgs.data(), envp);
    }
    return orig_execve == nullptr ? (errno = ENOSYS, -1) : orig_execve(filename, argv, envp);
}

void RuntimeHook::init(JNIEnv *env) {
    // Stage-2 regression guard: only guests that opted into virtual su
    // get the libc execve hook. Baseline guests (e.g. TikTok) run with
    // an unhooked libc, exactly as in v-baseline. The logging-only
    // Runtime.nativeLoad JNI hook was removed entirely.
    if (!suHookOptedIn.load(std::memory_order_acquire)) {
        ALOGD("Virtual su not opted in; skipping execve hook (baseline startup)");
        return;
    }
    libcHandle = xdl_open("libc.so", XDL_DEFAULT);
    void *execveSymbol = libcHandle == nullptr ? nullptr : xdl_sym(libcHandle, "execve", nullptr);
    if (execveSymbol != nullptr) {
        int hookResult = DobbyHook(execveSymbol, (void *) new_execve, (void **) &orig_execve);
        if (hookResult != 0) {
            ALOGE("Unable to install execve hook: %d", hookResult);
            orig_execve = nullptr;
        }
    } else {
        ALOGE("Unable to resolve execve from libc with xDL");
    }
}
