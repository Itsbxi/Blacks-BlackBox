



#include "BoxCore.h"
#include "Log.h"
#include "IO.h"
#include <jni.h>
#include <JniHook/JniHook.h>
#include <Hook/VMClassLoaderHook.h>
#include <Hook/UnixFileSystemHook.h>
#include <Hook/FileSystemHook.h>
#include <Hook/BinderHook.h>
#include <Hook/DexFileHook.h>
#include <Hook/RuntimeHook.h>
#include "Utils/HexDump.h"
#include "Utils/VirtualSpoof.h"
#include "hidden_api.h"
#include <atomic>
#include <cerrno>
#include <mutex>
#include <string>
#include <sys/mman.h>
#include <unistd.h>
#include "Dobby/dobby.h"
#include "xdl.h"
#include <lsplant.hpp>

struct {
    JavaVM *vm;
    jclass NativeCoreClass;
    jmethodID getCallingUidId;
    jmethodID redirectPathString;
    jmethodID redirectPathFile;
    jmethodID loadEmptyDex;
    jmethodID loadEmptyDexL;
    int api_level;
} VMEnv;

std::atomic<bool> virtualRootEnabled(false);
std::atomic<bool> virtualRootOnce(false);
std::atomic<bool> suHookOptedIn(false);

namespace {
std::mutex lsplantInitMutex;
bool lsplantInitialized = false;
int lsplantInitAttempts = 0;
void *artHandle = nullptr;
// Human-readable reason for the most recent LSPlant failure, surfaced
// to Java (activation log / exception message) instead of a bare
// "could not initialize". Guarded by lsplantInitMutex for writes from
// initializeLsPlant; inline-hook/symbol callbacks run on that thread.
std::string lsplantLastError;
int lsplantSymbolMisses = 0;

void *lsplantInlineHook(void *target, void *replacement) {
    // Do NOT pre-mprotect the target page RWX: libart lives in the ART
    // APEX, and SELinux denies execmod (PROT_WRITE|PROT_EXEC) on such
    // file-backed executable mappings for app domains, so the old
    // pre-mprotect failed and LSPlant::Init aborted before Dobby ever
    // ran (build-28: "LSPlant could not initialize for this ART
    // runtime" on Android 13). Dobby performs its own page-protection
    // handling (RW, patch, restore RX) exactly as in LSPosed.
    void *backup = nullptr;
    int result = DobbyHook(target, replacement, &backup);
    if (result != RS_SUCCESS || backup == nullptr) {
        ALOGE("Dobby failed to install LSPlant ART hook target=%p result=%d errno=%d",
              target, result, errno);
        if (lsplantLastError.empty()) {
            lsplantLastError = "Dobby inline hook failed";
        }
        return nullptr;
    }
    return backup;
}

bool initializeLsPlant(JNIEnv *env) {
    std::lock_guard<std::mutex> lock(lsplantInitMutex);
    if (lsplantInitialized) return true;
    // Retry on later calls instead of call_once poisoning the process
    // forever after one transient failure.
    lsplantInitAttempts++;
    lsplantLastError.clear();
    lsplantSymbolMisses = 0;
    if (artHandle == nullptr) {
        artHandle = xdl_open("libart.so", XDL_DEFAULT);
    }
    if (artHandle == nullptr) {
        lsplantLastError = "xdl_open(libart.so) failed";
        ALOGE("Unable to open libart for LSPlant (attempt %d)", lsplantInitAttempts);
        return false;
    }
    lsplant::InitInfo info;
    info.inline_hooker = lsplantInlineHook;
    info.inline_unhooker = [](void *function) {
        return DobbyDestroy(function) == RT_SUCCESS;
    };
    info.art_symbol_resolver = [](std::string_view symbol) {
        const std::string name(symbol);
        void *address = xdl_sym(artHandle, name.c_str(), nullptr);
        if (address == nullptr) {
            address = xdl_dsym(artHandle, name.c_str(), nullptr);
        }
        if (address == nullptr) {
            lsplantSymbolMisses++;
            if (lsplantSymbolMisses <= 8) {
                ALOGE("LSPlant: libart symbol not found: %s", name.c_str());
            }
            if (lsplantLastError.empty()) {
                lsplantLastError = "libart symbol not found: " + name;
            }
        }
        return address;
    };
    info.art_symbol_prefix_resolver = [](std::string_view prefix) {
        const std::string name(prefix);
        void *address = xdl_dsym_prefix(artHandle, name.c_str(), nullptr);
        if (address == nullptr) {
            address = xdl_sym(artHandle, name.c_str(), nullptr);
        }
        if (address == nullptr) {
            lsplantSymbolMisses++;
            if (lsplantSymbolMisses <= 8) {
                ALOGE("LSPlant: libart symbol prefix not found: %s", name.c_str());
            }
            if (lsplantLastError.empty()) {
                lsplantLastError = "libart symbol prefix not found: " + name;
            }
        }
        return address;
    };
    lsplantInitialized = lsplant::Init(env, info);
    if (!lsplantInitialized) {
        if (lsplantLastError.empty()) {
            lsplantLastError = "lsplant::Init returned false (symbol misses="
                    + std::to_string(lsplantSymbolMisses) + ")";
        }
        ALOGE("LSPlant initialization failed (attempt %d): %s",
              lsplantInitAttempts, lsplantLastError.c_str());
    } else {
        ALOGD("LSPlant initialized (attempt %d)", lsplantInitAttempts);
    }
    return lsplantInitialized;
}

std::string lsplantErrorDetail() {
    std::lock_guard<std::mutex> lock(lsplantInitMutex);
    return lsplantLastError;
}

void throwJavaException(JNIEnv *env, const char *message) {
    jclass exceptionClass = env->FindClass("java/lang/IllegalStateException");
    if (exceptionClass != nullptr) env->ThrowNew(exceptionClass, message);
}
}

JNIEnv *getEnv() {
    JNIEnv *env;
    VMEnv.vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    return env;
}

JNIEnv *ensureEnvCreated() {
    JNIEnv *env = getEnv();
    if (env == NULL) {
        VMEnv.vm->AttachCurrentThread(&env, NULL);
    }
    return env;
}

int BoxCore::getCallingUid(JNIEnv *env, int orig) {
    env = ensureEnvCreated();
    return env->CallStaticIntMethod(VMEnv.NativeCoreClass, VMEnv.getCallingUidId, orig);
}

jstring BoxCore::redirectPathString(JNIEnv *env, jstring path) {
    env = ensureEnvCreated();
    return (jstring) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathString, path);
}

jobject BoxCore::redirectPathFile(JNIEnv *env, jobject path) {
    env = ensureEnvCreated();
    return env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathFile, path);
}

jlongArray BoxCore::loadEmptyDex(JNIEnv *env) {
    env = ensureEnvCreated();
    return (jlongArray) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.loadEmptyDex);
}

int BoxCore::getApiLevel() {
    return VMEnv.api_level;
}

JavaVM *BoxCore::getJavaVM() {
    return VMEnv.vm;
}

void nativeHook(JNIEnv *env) {
    BaseHook::init(env);
    UnixFileSystemHook::init(env);
    FileSystemHook::init();
    VMClassLoaderHook::init(env);

    BinderHook::init(env);
    DexFileHook::init(env);
    RuntimeHook::init(env);
}

void hideXposed(JNIEnv *env, jclass clazz) {
    ALOGD("set hideXposed");
    VMClassLoaderHook::hideXposed();
}

void init(JNIEnv *env, jobject clazz, jint api_level) {
    ALOGD("NativeCore init.");
    VMEnv.api_level = api_level;
    jclass nativeCoreClass = env->FindClass(VMCORE_CLASS);
    if (nativeCoreClass == nullptr) {
        // Never let native init kill host/system process startup.
        if (env->ExceptionCheck()) env->ExceptionClear();
        ALOGE("NativeCore init: %s not found; native callbacks disabled", VMCORE_CLASS);
    } else {
        VMEnv.NativeCoreClass = (jclass) env->NewGlobalRef(nativeCoreClass);
        VMEnv.getCallingUidId = env->GetStaticMethodID(VMEnv.NativeCoreClass, "getCallingUid", "(I)I");
        VMEnv.redirectPathString = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                          "(Ljava/lang/String;)Ljava/lang/String;");
        VMEnv.redirectPathFile = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                        "(Ljava/io/File;)Ljava/io/File;");
        VMEnv.loadEmptyDex = env->GetStaticMethodID(VMEnv.NativeCoreClass, "loadEmptyDex",
                                                    "()[J");
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            ALOGE("NativeCore init: callback lookup failed; continuing degraded");
        }
    }
    JniHook::InitJniHook(env, api_level);
    if (env->ExceptionCheck()) env->ExceptionClear();
}

void nativeSetVirtualRootEnabled(
        JNIEnv *env, jclass clazz, jboolean enabled, jboolean oneShot) {
    virtualRootEnabled.store(enabled == JNI_TRUE, std::memory_order_release);
    virtualRootOnce.store(enabled == JNI_TRUE && oneShot == JNI_TRUE,
                          std::memory_order_release);
}

void nativeSetSuHookOptedIn(JNIEnv *env, jclass clazz, jboolean optedIn) {
    suHookOptedIn.store(optedIn == JNI_TRUE, std::memory_order_release);
}

// Explicit LSPlant initialization for module-scoped guests, called
// before module entry callbacks so a failure is diagnosed once (with
// the native reason) instead of surfacing as a bare hook failure
// inside onPackageReady. Returns nullptr on success, else the error.
jstring nativeInitLsPlant(JNIEnv *env, jclass clazz) {
    if (initializeLsPlant(env)) return nullptr;
    std::string detail = lsplantErrorDetail();
    if (detail.empty()) detail = "unknown LSPlant initialization failure";
    return env->NewStringUTF(detail.c_str());
}

void throwLsPlantInitException(JNIEnv *env) {
    std::string message = "LSPlant could not initialize for this ART runtime";
    std::string detail = lsplantErrorDetail();
    if (!detail.empty()) message += ": " + detail;
    throwJavaException(env, message.c_str());
}

jobject nativeHookMethod(JNIEnv *env, jclass clazz, jobject target,
                         jobject hooker, jobject callback) {
    if (target == nullptr || hooker == nullptr || callback == nullptr) {
        throwJavaException(env, "LSPlant hook arguments must not be null");
        return nullptr;
    }
    if (!initializeLsPlant(env)) {
        throwLsPlantInitException(env);
        return nullptr;
    }
    jobject backup = lsplant::Hook(env, target, hooker, callback);
    if (backup == nullptr && !env->ExceptionCheck()) {
        throwJavaException(env, "LSPlant failed to install the method hook");
    }
    return backup;
}

jboolean nativeUnhookMethod(JNIEnv *env, jclass clazz, jobject target) {
    if (target == nullptr) {
        throwJavaException(env, "LSPlant unhook target must not be null");
        return JNI_FALSE;
    }
    return lsplant::UnHook(env, target) ? JNI_TRUE : JNI_FALSE;
}

jboolean nativeDeoptimizeMethod(JNIEnv *env, jclass clazz, jobject target) {
    if (target == nullptr) {
        throwJavaException(env, "LSPlant deoptimization target must not be null");
        return JNI_FALSE;
    }
    if (!initializeLsPlant(env)) {
        throwLsPlantInitException(env);
        return JNI_FALSE;
    }
    return lsplant::Deoptimize(env, target) ? JNI_TRUE : JNI_FALSE;
}

void addIORule(JNIEnv *env, jclass clazz, jstring target_path,
               jstring relocate_path) {
    ALOGD("set addIORule");
    IO::addRule(env->GetStringUTFChars(target_path, JNI_FALSE),
                env->GetStringUTFChars(relocate_path, JNI_FALSE));
}

void enableIO(JNIEnv *env, jclass clazz) {
    ALOGD("set enableIO");
    IO::init(env);
    nativeHook(env);
}

bool disableHiddenApi(JNIEnv *env, jclass clazz) {
    ALOGD("set disableHiddenApi");
    if(!disable_hidden_api(env)){
        ALOGD("set disableHiddenApi Fail!!!");
        return false;
    }
    return true;
}

bool disableResourceLoading(JNIEnv *env, jclass clazz) {
    ALOGD("set disableResourceLoading");
    if(!disable_resource_loading()){
        ALOGD("set disableResourceLoading Fail!!!");
        return false;
    }
    return true;
}

void setDeviceSpoof(JNIEnv *env, jclass clazz,
                    jstring manufacturer,
                    jstring brand,
                    jstring model,
                    jstring device,
                    jstring product,
                    jstring fingerprint,
                    jstring serial) {
    const char *c_manufacturer = manufacturer ? env->GetStringUTFChars(manufacturer, JNI_FALSE) : nullptr;
    const char *c_brand = brand ? env->GetStringUTFChars(brand, JNI_FALSE) : nullptr;
    const char *c_model = model ? env->GetStringUTFChars(model, JNI_FALSE) : nullptr;
    const char *c_device = device ? env->GetStringUTFChars(device, JNI_FALSE) : nullptr;
    const char *c_product = product ? env->GetStringUTFChars(product, JNI_FALSE) : nullptr;
    const char *c_fingerprint = fingerprint ? env->GetStringUTFChars(fingerprint, JNI_FALSE) : nullptr;
    const char *c_serial = serial ? env->GetStringUTFChars(serial, JNI_FALSE) : nullptr;

    setDeviceSpoofValues(c_manufacturer, c_brand, c_model, c_device, c_product, c_fingerprint, c_serial);

    if (manufacturer) env->ReleaseStringUTFChars(manufacturer, c_manufacturer);
    if (brand) env->ReleaseStringUTFChars(brand, c_brand);
    if (model) env->ReleaseStringUTFChars(model, c_model);
    if (device) env->ReleaseStringUTFChars(device, c_device);
    if (product) env->ReleaseStringUTFChars(product, c_product);
    if (fingerprint) env->ReleaseStringUTFChars(fingerprint, c_fingerprint);
    if (serial) env->ReleaseStringUTFChars(serial, c_serial);
}

static JNINativeMethod gMethods[] = {
        {"disableHiddenApi", "()Z",                               (void *) disableHiddenApi},
        {"disableResourceLoading", "()Z",                         (void *) disableResourceLoading},
        {"hideXposed", "()V",                                     (void *) hideXposed},
        {"addIORule",  "(Ljava/lang/String;Ljava/lang/String;)V", (void *) addIORule},
        {"enableIO",   "()V",                                     (void *) enableIO},
        {"nativeInit", "(I)V",                                    (void *) init},
        {"nativeSetVirtualRootEnabled", "(ZZ)V",                  (void *) nativeSetVirtualRootEnabled},
        {"nativeSetSuHookOptedIn", "(Z)V",                        (void *) nativeSetSuHookOptedIn},
        {"initLsPlant", "()Ljava/lang/String;",                   (void *) nativeInitLsPlant},
        {"hookMethod", "(Ljava/lang/reflect/Method;Ljava/lang/Object;Ljava/lang/reflect/Method;)Ljava/lang/reflect/Method;", (void *) nativeHookMethod},
        {"unhookMethod", "(Ljava/lang/reflect/Method;)Z", (void *) nativeUnhookMethod},
        {"deoptimizeMethod", "(Ljava/lang/reflect/Method;)Z", (void *) nativeDeoptimizeMethod},
        {"setDeviceSpoof", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V", (void *) setDeviceSpoof},
};

int registerNativeMethods(JNIEnv *env, const char *className,
                          JNINativeMethod *gMethods, int numMethods) {
    jclass clazz;
    clazz = env->FindClass(className);
    if (clazz == nullptr) {
        return JNI_FALSE;
    }
    if (env->RegisterNatives(clazz, gMethods, numMethods) < 0) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

int registerNatives(JNIEnv *env) {
    if (!registerNativeMethods(env, VMCORE_CLASS, gMethods,
                               sizeof(gMethods) / sizeof(gMethods[0])))
        return JNI_FALSE;
    return JNI_TRUE;
}

void registerMethod(JNIEnv *jenv) {
    registerNatives(jenv);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    VMEnv.vm = vm;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_EVERSION;
    }
    registerMethod(env);
    return JNI_VERSION_1_6;
}
