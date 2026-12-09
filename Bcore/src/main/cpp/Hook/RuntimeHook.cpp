



#include "RuntimeHook.h"
#import "JniHook/JniHook.h"
#include "BoxCore.h"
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
    JNIEnv *env = nullptr;
    JavaVM *vm = BoxCore::getJavaVM();
    bool attached = false;
    if (vm != nullptr) {
        if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
            if (vm->AttachCurrentThread(&env, nullptr) == JNI_OK) attached = true;
        }
    }
    bool virtualRootEnabled = false;
    if (env != nullptr) {
        virtualRootEnabled = BoxCore::isVirtualRootEnabled(env);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            virtualRootEnabled = false;
        }
    }
    if (attached && vm != nullptr) vm->DetachCurrentThread();

    if (virtualRootEnabled && (isSuPath(filename) || (argv != nullptr && isSuPath(argv[0])))) {
        std::vector<char *> shellArgs;
        shellArgs.push_back(const_cast<char *>("sh"));
        if (argv != nullptr && argv[1] != nullptr) {
            if (strcmp(argv[1], "-c") == 0) {
                shellArgs.push_back(const_cast<char *>("-c"));
                shellArgs.push_back(const_cast<char *>(argv[2] == nullptr ? "" : argv[2]));
                for (int i = 3; argv[i] != nullptr; ++i) shellArgs.push_back(argv[i]);
            } else {
                errno = EACCES;
                return -1;
            }
        }
        shellArgs.push_back(nullptr);
        return orig_execve == nullptr
                ? (errno = ENOSYS, -1)
                : orig_execve("/system/bin/sh", shellArgs.data(), envp);
    }
    return orig_execve == nullptr ? (errno = ENOSYS, -1) : orig_execve(filename, argv, envp);
}

HOOK_JNI(jstring, nativeLoad, JNIEnv *env, jobject obj, jstring name, jobject class_loader) {
    const char *nameC = env->GetStringUTFChars(name, JNI_FALSE);
    ALOGD("nativeLoad: %s", nameC);
    jstring result = orig_nativeLoad(env, obj, name, class_loader);
    env->ReleaseStringUTFChars(name, nameC);
    return result;
}

HOOK_JNI(jstring, nativeLoad2, JNIEnv *env, jobject obj, jstring name, jobject class_loader,
         jobject caller) {
    const char *nameC = env->GetStringUTFChars(name, JNI_FALSE);
    ALOGD("nativeLoad: %s", nameC);
    jstring result = orig_nativeLoad2(env, obj, name, class_loader, caller);
    env->ReleaseStringUTFChars(name, nameC);
    return result;
}

void RuntimeHook::init(JNIEnv *env) {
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
    const char *className = "java/lang/Runtime";
    if (BoxCore::getApiLevel() >= __ANDROID_API_Q__) {
        JniHook::HookJniFun(env, className, "nativeLoad",
                            "(Ljava/lang/String;Ljava/lang/ClassLoader;Ljava/lang/Class;)Ljava/lang/String;",
                            (void *) new_nativeLoad2,
                            (void **) (&orig_nativeLoad2), true);
    } else {
        JniHook::HookJniFun(env, className, "nativeLoad",
                            "(Ljava/lang/String;Ljava/lang/ClassLoader;)Ljava/lang/String;",
                            (void *) new_nativeLoad,
                            (void **) (&orig_nativeLoad), true);
    }
}
