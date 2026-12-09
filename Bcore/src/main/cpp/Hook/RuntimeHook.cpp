



#include "RuntimeHook.h"
#import "JniHook/JniHook.h"
#include "BoxCore.h"
#include "Dobby/dobby.h"
#include <dlfcn.h>
#include <string.h>

typedef int (*execve_t)(const char *, char *const[], char *const[]);
static execve_t orig_execve = nullptr;

static int new_execve(const char *filename, char *const argv[], char *const envp[]) {
    JNIEnv *env = nullptr;
    JavaVM *vm = BoxCore::getJavaVM();
    if (vm != nullptr) {
        vm->AttachCurrentThread(&env, nullptr);
    }
    if (env != nullptr && BoxCore::isVirtualRootEnabled(env)) {
        bool isSu = false;
        if (filename != nullptr) {
            const char *base = strrchr(filename, '/');
            isSu = ((base != nullptr && strcmp(base + 1, "su") == 0) ||
                    strcmp(filename, "su") == 0);
        }
        if (!isSu && argv != nullptr && argv[0] != nullptr) {
            const char *base = strrchr(argv[0], '/');
            isSu = ((base != nullptr && strcmp(base + 1, "su") == 0) ||
                    strcmp(argv[0], "su") == 0);
        }
        if (isSu) {
            if (argv != nullptr && argv[0] != nullptr) {
                char **mutableArgv = const_cast<char **>(argv);
                mutableArgv[0] = const_cast<char *>("sh");
            }
            return orig_execve("/system/bin/sh", argv, envp);
        }
    }
    return orig_execve(filename, argv, envp);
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
    void *execveSymbol = dlsym(RTLD_DEFAULT, "execve");
    if (execveSymbol != nullptr) {
        DobbyHook(execveSymbol, (void *) new_execve, (void **) &orig_execve);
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
