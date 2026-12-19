

#include <jni.h>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include "JniHook.h"
#include "Log.h"
#include "ArtMethod.h"

static struct {
    int api_level;
    unsigned int art_field_size;
    int art_field_flags_offset;

    unsigned int art_method_size;
    int art_method_flags_offset;
    int art_method_native_offset;

    int class_flags_offset;

    jclass method_utils_class;
    jmethodID get_method_desc_id;
    jmethodID get_method_declaring_class_id;
    jmethodID get_method_name_id;

} HookEnv = {0, 0, -1, 0, -1, 0, -1, nullptr, nullptr, nullptr, nullptr};

// ArtMethod/ArtField pointers live in ART heap/image memory. Anything
// small (e.g. an encoded jfieldID such as a dex field index) or
// unaligned is not a pointer and must never be dereferenced.
// Observed on Android 13 (OPPO CPH2333): GetFieldMethod returned 0xf,
// and the field-flags scan dereferenced 0xf + 4 = 0x13, killing the
// :black system process at startup on every launch.
static bool IsPlausibleArtPointer(const void *ptr) {
    auto addr = reinterpret_cast<uintptr_t>(ptr);
    return addr >= 0x10000 && addr < (uintptr_t{1} << 48) && (addr & 0x3) == 0;
}

static bool ClearPendingException(JNIEnv *env) {
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return true;
    }
    return false;
}

// The :black system process only serves Binder IPC; JNI hooks and
// setAccessible are guest-process features. Skip offset scanning
// there so a hook-init problem can never take down the process that
// clone/install depends on. Natives are still registered (they
// no-op while offsets are unknown) to avoid UnsatisfiedLinkError.
static bool IsBlackSystemProcess() {
    FILE *fp = fopen("/proc/self/cmdline", "r");
    if (fp == nullptr) {
        return false;
    }
    char buf[256] = {0};
    size_t len = fread(buf, 1, sizeof(buf) - 1, fp);
    fclose(fp);
    if (len == 0) {
        return false;
    }
    // cmdline is NUL-separated; process name is the first entry.
    size_t nameLen = strlen(buf);
    static const char suffix[] = ":black";
    size_t suffixLen = sizeof(suffix) - 1;
    return nameLen > suffixLen &&
           memcmp(buf + nameLen - suffixLen, suffix, suffixLen) == 0;
}

static const char *GetMethodDesc(JNIEnv *env, jobject javaMethod) {
    if (HookEnv.method_utils_class == nullptr || HookEnv.get_method_desc_id == nullptr) {
        return nullptr;
    }
    auto desc = reinterpret_cast<jstring>(env->CallStaticObjectMethod(HookEnv.method_utils_class,
                                                                      HookEnv.get_method_desc_id,
                                                                      javaMethod));
    if (desc == nullptr || ClearPendingException(env)) {
        return nullptr;
    }
    return env->GetStringUTFChars(desc, JNI_FALSE);
}

static const char *GetMethodDeclaringClass(JNIEnv *env, jobject javaMethod) {
    if (HookEnv.method_utils_class == nullptr ||
        HookEnv.get_method_declaring_class_id == nullptr) {
        return nullptr;
    }
    auto desc = reinterpret_cast<jstring>(env->CallStaticObjectMethod(HookEnv.method_utils_class,
                                                                      HookEnv.get_method_declaring_class_id,
                                                                      javaMethod));
    if (desc == nullptr || ClearPendingException(env)) {
        return nullptr;
    }
    return env->GetStringUTFChars(desc, JNI_FALSE);
}

static const char *GetMethodName(JNIEnv *env, jobject javaMethod) {
    if (HookEnv.method_utils_class == nullptr || HookEnv.get_method_name_id == nullptr) {
        return nullptr;
    }
    auto desc = reinterpret_cast<jstring>(env->CallStaticObjectMethod(HookEnv.method_utils_class,
                                                                      HookEnv.get_method_name_id,
                                                                      javaMethod));
    if (desc == nullptr || ClearPendingException(env)) {
        return nullptr;
    }
    return env->GetStringUTFChars(desc, JNI_FALSE);
}

inline static uint32_t GetAccessFlags(const char *art_method, int flags_offset) {
    return *reinterpret_cast<const uint32_t *>(art_method + flags_offset);
}

inline static bool SetAccessFlags(char *art_method, int flags_offset, uint32_t flags) {
    *reinterpret_cast<uint32_t *>(art_method + flags_offset) = flags;
    return true;
}

inline static bool AddAccessFlag(char *art_method, int flags_offset, uint32_t flag) {
    if (art_method == nullptr || flags_offset < 0) {
        return false;
    }
    uint32_t old_flag = GetAccessFlags(art_method, flags_offset);
    uint32_t new_flag = old_flag | flag;
    return new_flag != old_flag && SetAccessFlags(art_method, flags_offset, new_flag);
}

inline static bool ClearAccessFlag(char *art_method, int flags_offset, uint32_t flag) {
    if (art_method == nullptr || flags_offset < 0) {
        return false;
    }
    uint32_t old_flag = GetAccessFlags(art_method, flags_offset);
    uint32_t new_flag = old_flag & ~flag;
    return new_flag != old_flag && SetAccessFlags(art_method, flags_offset, new_flag);
}

inline static bool HasAccessFlag(char *art_method, uint32_t flag) {
    if (art_method == nullptr || HookEnv.art_method_flags_offset < 0) {
        return false;
    }
    uint32_t flags = GetAccessFlags(art_method, HookEnv.art_method_flags_offset);
    ALOGD("AccessFlag:flags = 0x%x,flag = 0x%x",flags,flag);
    return (flags & flag) == flag;
}


inline static bool IsNativeMethod(char *art_method) {
    return HasAccessFlag(art_method, kAccNative);
}

inline static bool ClearFastNativeFlag(char *art_method) {
    return HookEnv.api_level < __ANDROID_API_P__ &&
           ClearAccessFlag(art_method, HookEnv.art_method_flags_offset, kAccFastNative);
}

static void *GetArtMethod(JNIEnv *env, jclass clazz, jmethodID methodId) {
    if (clazz == nullptr || methodId == nullptr) {
        ClearPendingException(env);
        return nullptr;
    }
    if (HookEnv.api_level >= __ANDROID_API_Q__) {
        jclass executable = env->FindClass("java/lang/reflect/Executable");
        if (executable == nullptr) {
            ClearPendingException(env);
            return IsPlausibleArtPointer(methodId) ? methodId : nullptr;
        }
        jfieldID artId = env->GetFieldID(executable, "artMethod", "J");
        if (artId == nullptr) {
            ClearPendingException(env);
            return IsPlausibleArtPointer(methodId) ? methodId : nullptr;
        }
        jobject method = env->ToReflectedMethod(clazz, methodId, true);
        if (method == nullptr) {
            ClearPendingException(env);
            return IsPlausibleArtPointer(methodId) ? methodId : nullptr;
        }
        auto *artMethod = reinterpret_cast<void *>(env->GetLongField(method, artId));
        if (ClearPendingException(env) || !IsPlausibleArtPointer(artMethod)) {
            ALOGE("GetArtMethod: implausible artMethod %p, disabling", artMethod);
            return nullptr;
        }
        return artMethod;
    } else {
        return IsPlausibleArtPointer(methodId) ? methodId : nullptr;
    }
}

static void *GetFieldMethod(JNIEnv *env, jobject field) {
    if (field == nullptr) {
        ClearPendingException(env);
        return nullptr;
    }
    if (HookEnv.api_level >= __ANDROID_API_Q__) {
        // Android 13's java.lang.reflect.Field has no getArtField()
        // method and no "artField" long field either: it stores
        // artFieldIndex/offset/accessFlags ints. GetFieldID below
        // therefore fails on API 33, and FromReflectedField returns
        // an encoded jfieldID (observed 0xf/0x11, i.e. small indices),
        // NOT a dereferenceable ArtField*. The previous fallback
        // returned that encoded ID and InitJniHook dereferenced it,
        // segfaulting at 0x13. Return nullptr instead: field
        // setAccessible is disabled on such runtimes, which is safe
        // (nothing in the guest path depends on it), while method
        // hooking keeps working via Executable.artMethod.
        jclass fieldClass = env->FindClass("java/lang/reflect/Field");
        if (fieldClass == nullptr) {
            ClearPendingException(env);
            return nullptr;
        }
        jfieldID artFieldId = env->GetFieldID(fieldClass, "artField", "J");
        if (artFieldId == nullptr) {
            ClearPendingException(env);
            ALOGD("GetFieldMethod: no Field.artField on this runtime; field access flags disabled");
            return nullptr;
        }
        auto *artField = reinterpret_cast<void *>(env->GetLongField(field, artFieldId));
        if (ClearPendingException(env) || !IsPlausibleArtPointer(artField)) {
            ALOGE("GetFieldMethod: implausible artField %p, disabling", artField);
            return nullptr;
        }
        return artField;
    } else {
        void *fieldId = env->FromReflectedField(field);
        if (ClearPendingException(env) || !IsPlausibleArtPointer(fieldId)) {
            return nullptr;
        }
        return fieldId;
    }
}

bool CheckFlags(void *artMethod) {
    char *method = static_cast<char *>(artMethod);
    if (method == nullptr) {
        return false;
    }
    if (!HasAccessFlag(method, kAccNative)) {
        ALOGD("Method is not native, skipping hook");
        return false;
    }
    ClearFastNativeFlag(method);
    return true;
}

void JniHook::HookJniFun(JNIEnv *env, jobject java_method, void *new_fun,
                         void **orig_fun, bool is_static) {
    const char *class_name = GetMethodDeclaringClass(env, java_method);
    const char *method_name = GetMethodName(env, java_method);
    const char *sign = GetMethodDesc(env, java_method);
    if (class_name == nullptr || method_name == nullptr || sign == nullptr) {
        ALOGE("HookJniFun: unable to resolve method metadata, skipping hook");
        return;
    }
    HookJniFun(env, class_name, method_name, sign, new_fun, orig_fun, is_static);
}

void
JniHook::HookJniFun(JNIEnv *env, const char *class_name, const char *method_name, const char *sign,
                    void *new_fun, void **orig_fun, bool is_static) {
    if (HookEnv.art_method_native_offset == 0 || HookEnv.art_method_flags_offset < 0) {
        return;
    }
    jclass clazz = env->FindClass(class_name);
    if (!clazz) {
        ALOGD("findClass fail: %s %s", class_name, method_name);
        env->ExceptionClear();
        return;
    }
    jmethodID method = nullptr;
    if (is_static) {
        method = env->GetStaticMethodID(clazz, method_name, sign);
    } else {
        method = env->GetMethodID(clazz, method_name, sign);
    }
    if (!method) {
        env->ExceptionClear();
        ALOGD("get method id fail: %s %s", class_name, method_name);
        return;
    }
    JNINativeMethod gMethods[] = {
            {method_name, sign, (void *) new_fun},
    };

    auto artMethod = reinterpret_cast<uintptr_t *>(GetArtMethod(env, clazz, method));
    if (artMethod == nullptr || !CheckFlags(artMethod)) {
        ALOGD("Skipping hook for non-native method: %s.%s", class_name, method_name);
        return;
    }
    *orig_fun = reinterpret_cast<void *>(artMethod[HookEnv.art_method_native_offset]);
    if (env->RegisterNatives(clazz, gMethods, 1) < 0) {
        ClearPendingException(env);
        ALOGE("jni hook error. class：%s, method：%s", class_name, method_name);
        return;
    }

    if (HookEnv.api_level == __ANDROID_API_O__ || HookEnv.api_level == __ANDROID_API_O_MR1__) {
        AddAccessFlag((char *) artMethod, HookEnv.art_method_flags_offset, kAccFastNative);
    }
    ALOGD("register class：%s, method：%s success!", class_name, method_name);
}

__attribute__((section (".mytext")))  JNICALL void native_offset
        (JNIEnv *env, jclass obj) {
}

__attribute__((section (".mytext")))  JNICALL void native_offset2
        (JNIEnv *env, jclass obj) {
}

__attribute__((section (".mytext")))  JNICALL void set_method_accessible
        (JNIEnv *env, jclass obj, jclass clazz, jobject method) {
    if (method == nullptr || HookEnv.art_method_flags_offset < 0) {
        return;
    }
    jmethodID methodId = env->FromReflectedMethod(method);
    if (methodId == nullptr || ClearPendingException(env)) {
        return;
    }
    char *art_method = static_cast<char *>(GetArtMethod(env, clazz, methodId));
    if (art_method == nullptr) {
        return;
    }
    AddAccessFlag(art_method, HookEnv.art_method_flags_offset, kAccPublic);
    if (HookEnv.api_level >= __ANDROID_API_Q__) {
        AddAccessFlag(art_method, HookEnv.art_method_flags_offset, kAccPublicApi);
    }
}

__attribute__((section (".mytext")))  JNICALL void set_field_accessible
        (JNIEnv *env, jclass obj, jclass clazz, jobject field) {
    if (field == nullptr || HookEnv.art_field_flags_offset < 0) {
        // No ArtField pointer available on this runtime (e.g.
        // Android 13); field access flags stay as-is.
        return;
    }
    char *artField = static_cast<char *>(GetFieldMethod(env, field));
    if (artField == nullptr) {
        return;
    }
    AddAccessFlag(artField, HookEnv.art_field_flags_offset, kAccPublic);
    if (HookEnv.api_level >= __ANDROID_API_Q__) {
        AddAccessFlag(artField, HookEnv.art_field_flags_offset, kAccPublicApi);
    }
    ClearAccessFlag(artField, HookEnv.art_field_flags_offset, kAccFinal);
}

void registerNative(JNIEnv *env) {
    jclass clazz = env->FindClass("top/niunaijun/jnihook/jni/JniHook");
    if (clazz == nullptr) {
        ClearPendingException(env);
        ALOGE("jni register error: JniHook class not found.");
        return;
    }
    JNINativeMethod gMethods[] = {
            {"nativeOffset",  "()V",                                            (void *) native_offset},
            {"nativeOffset2", "()V",                                            (void *) native_offset2},
            {"setAccessible", "(Ljava/lang/Class;Ljava/lang/reflect/Method;)V", (void *) set_method_accessible},
            {"setAccessible", "(Ljava/lang/Class;Ljava/lang/reflect/Field;)V",  (void *) set_field_accessible},
    };
    if (env->RegisterNatives(clazz, gMethods, sizeof(gMethods) / sizeof(gMethods[0])) < 0) {
        ClearPendingException(env);
        ALOGE("jni register error.");
    }
}

void JniHook::InitJniHook(JNIEnv *env, int api_level) {
    HookEnv.api_level = api_level;
    registerNative(env);

    if (IsBlackSystemProcess()) {
        ALOGD("InitJniHook: skipping offset scan in :black system process");
        return;
    }

    jclass clazz = env->FindClass("top/niunaijun/jnihook/jni/JniHook");
    if (clazz == nullptr) {
        ClearPendingException(env);
        ALOGE("init jni hook error. JniHook class not found; hooks disabled");
        return;
    }
    jmethodID nativeOffsetId = env->GetStaticMethodID(clazz, "nativeOffset", "()V");
    jmethodID nativeOffset2Id = env->GetStaticMethodID(clazz, "nativeOffset2", "()V");
    jfieldID nativeOffsetFieldId = env->GetStaticFieldID(clazz, "NATIVE_OFFSET", "I");
    jfieldID nativeOffsetField2Id = env->GetStaticFieldID(clazz, "NATIVE_OFFSET_2", "I");
    if (nativeOffsetId == nullptr || nativeOffset2Id == nullptr ||
        nativeOffsetFieldId == nullptr || nativeOffsetField2Id == nullptr) {
        ClearPendingException(env);
        ALOGE("init jni hook error. probe members not found; hooks disabled");
        return;
    }

    // Field probe: may legitimately be unavailable (Android 13 has
    // no Field.artField). That only disables field setAccessible;
    // method hooking below must still initialize.
    void *nativeOffsetField = GetFieldMethod(
            env, env->ToReflectedField(clazz, nativeOffsetFieldId, true));
    void *nativeOffsetField2 = GetFieldMethod(
            env, env->ToReflectedField(clazz, nativeOffsetField2Id, true));
    ClearPendingException(env);
    if (nativeOffsetField != nullptr && nativeOffsetField2 != nullptr) {
        auto fieldSize = static_cast<intptr_t>(
                reinterpret_cast<uintptr_t>(nativeOffsetField2) -
                reinterpret_cast<uintptr_t>(nativeOffsetField));
        if (fieldSize >= 8 && fieldSize <= 256) {
            HookEnv.art_field_size = static_cast<unsigned int>(fieldSize);
        } else {
            ALOGE("init jni hook: implausible art_field_size %zd; field flags disabled",
                  static_cast<size_t>(fieldSize));
            nativeOffsetField = nullptr;
        }
    } else {
        nativeOffsetField = nullptr;
    }

    void *nativeOffset = GetArtMethod(env, clazz, nativeOffsetId);
    void *nativeOffset2 = GetArtMethod(env, clazz, nativeOffset2Id);
    if (nativeOffset == nullptr || nativeOffset2 == nullptr) {
        ALOGE("init jni hook error. ArtMethod probe unavailable; hooks disabled");
        return;
    }
    auto methodSize = static_cast<intptr_t>(
            reinterpret_cast<uintptr_t>(nativeOffset2) -
            reinterpret_cast<uintptr_t>(nativeOffset));
    if (methodSize < 8 || methodSize > 256) {
        ALOGE("init jni hook error. implausible art_method_size %zd; hooks disabled",
              static_cast<size_t>(methodSize));
        return;
    }
    HookEnv.art_method_size = static_cast<unsigned int>(methodSize);

    auto artMethod = reinterpret_cast<uintptr_t *>(nativeOffset);
    unsigned int wordCount = HookEnv.art_method_size / sizeof(uintptr_t);
    bool foundNativeOffset = false;
    for (unsigned int i = 0; i < wordCount; ++i) {
        if (reinterpret_cast<void *>(artMethod[i]) == native_offset) {
            HookEnv.art_method_native_offset = static_cast<int>(i);
            foundNativeOffset = true;
            break;
        }
    }
    if (!foundNativeOffset) {
        ALOGE("init jni hook error. art_method_native_offset not found!");
        return;
    }

    uint32_t flags = 0x0;
    flags = flags | kAccPublic;
    flags = flags | kAccStatic;
    flags = flags | kAccNative;
    flags = flags | kAccFinal;
    if (api_level >= __ANDROID_API_Q__) {
        flags = flags | kAccPublicApi;
    }
    if (api_level >= __ANDROID_API_S__) {
        flags = flags | kAccNterpInvokeFastPathFlag;
    }

    char *start = reinterpret_cast<char *>(artMethod);
    bool foundMethodFlags = false;
    for (unsigned int offset = sizeof(uint32_t); offset + sizeof(uint32_t) <= HookEnv.art_method_size;
         offset += sizeof(uint32_t)) {
        auto value = *reinterpret_cast<uint32_t *>(start + offset);
        if (value == flags) {
            HookEnv.art_method_flags_offset = static_cast<int>(offset);
            foundMethodFlags = true;
            break;
        }
    }
    if (!foundMethodFlags) {
        ALOGE("init jni hook error. art_method_flags_offset not found!");
        HookEnv.art_method_native_offset = 0;
        return;
    }

    if (nativeOffsetField != nullptr && HookEnv.art_field_size > 0) {
        flags = 0x0;
        flags = flags | kAccPublic;
        flags = flags | kAccStatic;
        flags = flags | kAccFinal;
        if (api_level >= __ANDROID_API_Q__) {
            flags = flags | kAccPublicApi;
        }
        char *fieldStart = reinterpret_cast<char *>(nativeOffsetField);
        for (unsigned int offset = sizeof(int32_t);
             offset + sizeof(int32_t) <= HookEnv.art_field_size;
             offset += sizeof(int32_t)) {
            auto value = *reinterpret_cast<int32_t *>(fieldStart + offset);
            if (value == static_cast<int32_t>(flags)) {
                HookEnv.art_field_flags_offset = static_cast<int>(offset);
                break;
            }
        }
        if (HookEnv.art_field_flags_offset < 0) {
            ALOGE("init jni hook: art_field_flags_offset not found; field flags disabled");
        }
    }

    HookEnv.method_utils_class = env->FindClass("top/niunaijun/jnihook/MethodUtils");
    if (HookEnv.method_utils_class == nullptr) {
        ClearPendingException(env);
        ALOGE("init jni hook: MethodUtils not found; reflective hook lookup disabled");
        return;
    }
    HookEnv.get_method_desc_id = env->GetStaticMethodID(HookEnv.method_utils_class, "getDesc",
                                                        "(Ljava/lang/reflect/Method;)Ljava/lang/String;");
    HookEnv.get_method_declaring_class_id = env->GetStaticMethodID(HookEnv.method_utils_class,
                                                                   "getDeclaringClass",
                                                                   "(Ljava/lang/reflect/Method;)Ljava/lang/String;");
    HookEnv.get_method_name_id = env->GetStaticMethodID(HookEnv.method_utils_class, "getMethodName",
                                                        "(Ljava/lang/reflect/Method;)Ljava/lang/String;");
    ClearPendingException(env);
}
