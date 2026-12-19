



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
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <mutex>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>
#include "Dobby/dobby.h"
#include "xdl.h"
#include <lsplant.hpp>
// Bundled XZ Embedded decoder (0BSD, xz/COPYING) for libart
// .gnu_debugdata; the platform liblzma is not dlopen-able from app
// processes (linker namespace: build-36 "liblzma.so not found").
#define XZ_USE_CRC64
extern "C" {
#include "xz/xz.h"
}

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
// Diagnostics for the most recent LSPlant failure, surfaced to Java
// (activation log / exception message). LSPlant 6.4 treats the
// VisiblyInitializedCallback hooks (AdjustThreadVisibilityCounter /
// MarkVisiblyInitialized) as OPTIONAL: HookSyms(...) result is ignored
// in ClassLinker::Init, and AdjustThreadVisibilityCounter is a private
// method that ART often inlines, so it legitimately has no symbol on
// many builds (OPPO Android 13 included). The old code recorded that
// optional miss as THE error and masked the real Init failure, and a
// retry then reported "symbol misses=0" because lsplant::Init caches
// its first result in a function-local static. So: record EVERY miss
// and Dobby failure, mark the optional ones, and retain the first
// attempt's detail.
std::string lsplantLastError;
std::string lsplantFirstError;
std::vector<std::string> lsplantMisses;
std::vector<std::string> lsplantDobbyFailures;
// Which non-trivial strategy resolved a symbol (gnu_debugdata,
// variant alias, supplied implementation), for the activation log.
std::vector<std::string> lsplantStrategies;

void recordStrategy(const std::string &name, const std::string &how) {
    std::string entry = name + " via " + how;
    for (const auto &e : lsplantStrategies) if (e == entry) return;
    lsplantStrategies.push_back(entry);
    ALOGD("LSPlant symbol %s", entry.c_str());
}
std::atomic<bool> lsplantFirstHookLogged{false};

bool isOptionalArtSymbol(const std::string &name) {
    return name.find("AdjustThreadVisibilityCounter") != std::string::npos ||
           name.find("MarkVisiblyInitialized") != std::string::npos;
}

// --- ElfImg-style fallback resolver (as LSPosed/LSPatch use) --------
// xDL reads libart's .symtab/.gnu_debugdata from disk; if that fails
// (path resolution, stripped debugdata, vendor layout) every hidden
// symbol misses and Init fails. This fallback mirrors SandHook::ElfImg:
// find libart's exact path + load base in /proc/self/maps, mmap the
// file, and linear-search .symtab and .dynsym.
struct ElfArtResolver {
    bool tried = false;
    uintptr_t loadBias = 0;
    char *map = nullptr;
    size_t mapSize = 0;
    struct Table {
        const ElfW(Sym) *syms = nullptr;
        size_t count = 0;
        const char *strs = nullptr;
        size_t strSize = 0;
    };
    Table symtab;
    Table dynsym;
    // .gnu_debugdata: XZ-compressed mini-ELF with the full .symtab.
    // Stripped libart (symtab=0 on OPPO Android 13) keeps hidden ART
    // symbols only there; xDL's own debugdata path depends on
    // force-loading the platform liblzma, which fails in the guest
    // (linker namespace). Parse it ourselves with the bundled XZ
    // Embedded decoder (xzDecompress below) and log the outcome.
    Table debugSymtab;
    char *debugMap = nullptr;
    size_t debugMapSize = 0;
    std::string diag = "elf-fallback not tried";

    void load() {
        if (tried) return;
        tried = true;
        std::string path;
        uintptr_t base = 0;
        if (FILE *maps = fopen("/proc/self/maps", "r")) {
            char *line = nullptr;
            size_t cap = 0;
            ssize_t n;
            while ((n = getline(&line, &cap, maps)) > 0) {
                std::string_view sv(line, static_cast<size_t>(n));
                if (sv.find("libart.so") == std::string_view::npos) continue;
                unsigned long start = 0, offset = 0;
                char perms[8] = {};
                if (sscanf(line, "%lx-%*lx %7s %lx", &start, perms, &offset) != 3) continue;
                auto slash = sv.find(" /");
                if (slash == std::string_view::npos) continue;
                std::string candidate(sv.substr(slash + 1));
                while (!candidate.empty() &&
                       (candidate.back() == '\n' || candidate.back() == ' '))
                    candidate.pop_back();
                if (offset == 0 && (base == 0 || start < base)) {
                    base = start;
                    path = candidate;
                }
            }
            free(line);
            fclose(maps);
        }
        if (path.empty()) {
#if defined(__LP64__)
            path = "/apex/com.android.art/lib64/libart.so";
#else
            path = "/apex/com.android.art/lib/libart.so";
#endif
        }
        int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            diag = "elf-fallback open failed path=" + path +
                   " errno=" + std::to_string(errno);
            ALOGE("LSPlant %s", diag.c_str());
            return;
        }
        struct stat st {};
        if (fstat(fd, &st) != 0 || st.st_size <= 0) {
            diag = "elf-fallback fstat failed path=" + path;
            close(fd);
            return;
        }
        mapSize = static_cast<size_t>(st.st_size);
        void *m = mmap(nullptr, mapSize, PROT_READ, MAP_PRIVATE, fd, 0);
        close(fd);
        if (m == MAP_FAILED) {
            diag = "elf-fallback mmap failed path=" + path +
                   " errno=" + std::to_string(errno);
            return;
        }
        map = static_cast<char *>(m);
        auto *ehdr = reinterpret_cast<ElfW(Ehdr) *>(map);
        if (mapSize < sizeof(ElfW(Ehdr)) ||
            memcmp(ehdr->e_ident, ELFMAG, SELFMAG) != 0 ||
            ehdr->e_shoff == 0 || ehdr->e_shnum == 0 ||
            ehdr->e_shoff + ehdr->e_shnum * sizeof(ElfW(Shdr)) > mapSize) {
            diag = "elf-fallback bad ELF/section headers path=" + path;
            return;
        }
        // Load bias from program headers (in-file copy).
        uintptr_t minVaddr = UINTPTR_MAX;
        if (ehdr->e_phoff != 0 &&
            ehdr->e_phoff + ehdr->e_phnum * sizeof(ElfW(Phdr)) <= mapSize) {
            auto *phdrs = reinterpret_cast<ElfW(Phdr) *>(map + ehdr->e_phoff);
            for (int i = 0; i < ehdr->e_phnum; i++) {
                if (phdrs[i].p_type == PT_LOAD && phdrs[i].p_vaddr < minVaddr)
                    minVaddr = phdrs[i].p_vaddr;
            }
        }
        if (base == 0 || minVaddr == UINTPTR_MAX) {
            diag = "elf-fallback no load base path=" + path;
            return;
        }
        loadBias = base - minVaddr;
        auto *shdrs = reinterpret_cast<ElfW(Shdr) *>(map + ehdr->e_shoff);
        const char *shstr = nullptr;
        size_t shstrSize = 0;
        if (ehdr->e_shstrndx < ehdr->e_shnum) {
            auto &sh = shdrs[ehdr->e_shstrndx];
            if (sh.sh_offset + sh.sh_size <= mapSize) {
                shstr = map + sh.sh_offset;
                shstrSize = sh.sh_size;
            }
        }
        size_t debugdataOffset = 0;
        size_t debugdataSize = 0;
        for (int i = 0; i < ehdr->e_shnum; i++) {
            auto &sh = shdrs[i];
            const char *name = (shstr != nullptr && sh.sh_name < shstrSize)
                                   ? shstr + sh.sh_name : "";
            if (sh.sh_type == SHT_PROGBITS &&
                strcmp(name, ".gnu_debugdata") == 0 &&
                sh.sh_offset + sh.sh_size <= mapSize) {
                debugdataOffset = sh.sh_offset;
                debugdataSize = sh.sh_size;
                continue;
            }
            if (sh.sh_type != SHT_SYMTAB && sh.sh_type != SHT_DYNSYM) continue;
            if (sh.sh_link >= ehdr->e_shnum) continue;
            auto &strSh = shdrs[sh.sh_link];
            if (sh.sh_offset + sh.sh_size > mapSize ||
                strSh.sh_offset + strSh.sh_size > mapSize ||
                sh.sh_entsize != sizeof(ElfW(Sym)))
                continue;
            Table t;
            t.syms = reinterpret_cast<const ElfW(Sym) *>(map + sh.sh_offset);
            t.count = sh.sh_size / sh.sh_entsize;
            t.strs = map + strSh.sh_offset;
            t.strSize = strSh.sh_size;
            const char *secName = (shstr != nullptr && sh.sh_name < shstrSize)
                                      ? shstr + sh.sh_name
                                      : "";
            if (sh.sh_type == SHT_SYMTAB && strcmp(secName, ".symtab") == 0)
                symtab = t;
            else if (sh.sh_type == SHT_DYNSYM)
                dynsym = t;
        }
        std::string debugDiag = "debugdata=absent";
        if (debugdataSize > 0) {
            debugDiag = parseDebugData(
                reinterpret_cast<const uint8_t *>(map + debugdataOffset),
                debugdataSize);
        }
        diag = "elf-fallback path=" + path +
               " symtab=" + std::to_string(symtab.count) +
               " dynsym=" + std::to_string(dynsym.count) +
               " " + debugDiag;
        ALOGD("LSPlant %s", diag.c_str());
    }

    // XZ-decompress .gnu_debugdata with the bundled XZ Embedded
    // decoder (xz/, 0BSD). The previous platform-liblzma dlopen path
    // always failed in the guest: liblzma.so is not in the app
    // linker namespace (build-36: debugdata=303672B present, but
    // "liblzma dlopen failed: library \"liblzma.so\" not found"), so
    // every hidden ART symbol that only exists in the debugdata
    // symtab missed. Returns nullptr and sets error on failure.
    uint8_t *xzDecompress(const uint8_t *src, size_t srcSize,
                          size_t *outSize, std::string &error) {
        static std::once_flag crcOnce;
        std::call_once(crcOnce, [] {
            xz_crc32_init();
            xz_crc64_init();
        });
        struct xz_dec *dec = xz_dec_init(XZ_DYNALLOC, 64u << 20);
        if (dec == nullptr) {
            error = "bundled xz_dec_init failed";
            return nullptr;
        }
        size_t dstCapacity = srcSize * 4 + 65536;
        uint8_t *dst = nullptr;
        enum xz_ret ret = XZ_OK;
        struct xz_buf buf {};
        buf.in = src;
        buf.in_size = srcSize;
        while (true) {
            auto *grown = static_cast<uint8_t *>(realloc(dst, dstCapacity));
            if (grown == nullptr) {
                free(dst);
                xz_dec_end(dec);
                error = "bundled xz decompress out of memory";
                return nullptr;
            }
            dst = grown;
            buf.out = dst;
            buf.out_size = dstCapacity;
            ret = xz_dec_run(dec, &buf);
            if (ret == XZ_STREAM_END) break;
            if (ret != XZ_OK || buf.out_pos < dstCapacity) {
                // Real error, or decoder needs more input than the
                // section holds (truncated/corrupt debugdata).
                free(dst);
                xz_dec_end(dec);
                error = "bundled xz_dec_run failed ret=" +
                        std::to_string(static_cast<int>(ret)) +
                        " in=" + std::to_string(buf.in_pos) + "/" +
                        std::to_string(srcSize) +
                        " out=" + std::to_string(buf.out_pos);
                return nullptr;
            }
            if (dstCapacity > (64u << 20)) {
                free(dst);
                xz_dec_end(dec);
                error = "bundled xz decompressed size unreasonable";
                return nullptr;
            }
            dstCapacity *= 2;
        }
        xz_dec_end(dec);
        *outSize = buf.out_pos;
        error = "xz=bundled";
        return dst;
    }

    std::string parseDebugData(const uint8_t *src, size_t srcSize) {
        std::string error;
        size_t outSize = 0;
        uint8_t *out = xzDecompress(src, srcSize, &outSize, error);
        if (out == nullptr) {
            return "debugdata=" + std::to_string(srcSize) + "B " + error;
        }
        debugMap = reinterpret_cast<char *>(out);
        debugMapSize = outSize;
        if (outSize < sizeof(ElfW(Ehdr))) return "debugdata=bad-mini-elf";
        auto *ehdr = reinterpret_cast<ElfW(Ehdr) *>(debugMap);
        if (memcmp(ehdr->e_ident, ELFMAG, SELFMAG) != 0 ||
            ehdr->e_shoff == 0 || ehdr->e_shnum == 0 ||
            ehdr->e_shoff + ehdr->e_shnum * sizeof(ElfW(Shdr)) > outSize) {
            return "debugdata=bad-mini-elf-sections";
        }
        auto *shdrs = reinterpret_cast<ElfW(Shdr) *>(debugMap + ehdr->e_shoff);
        for (int i = 0; i < ehdr->e_shnum; i++) {
            auto &sh = shdrs[i];
            if (sh.sh_type != SHT_SYMTAB) continue;
            if (sh.sh_link >= ehdr->e_shnum) continue;
            auto &strSh = shdrs[sh.sh_link];
            if (sh.sh_offset + sh.sh_size > outSize ||
                strSh.sh_offset + strSh.sh_size > outSize ||
                sh.sh_entsize != sizeof(ElfW(Sym)))
                continue;
            debugSymtab.syms =
                reinterpret_cast<const ElfW(Sym) *>(debugMap + sh.sh_offset);
            debugSymtab.count = sh.sh_size / sh.sh_entsize;
            debugSymtab.strs = debugMap + strSh.sh_offset;
            debugSymtab.strSize = strSh.sh_size;
            break;
        }
        return "debugdata=" + std::to_string(srcSize) + "B->" +
               std::to_string(outSize) + "B debugSymtab=" +
               std::to_string(debugSymtab.count) + " " + error;
    }

    void *lookupIn(const Table &t, const std::string &name, bool prefix) const {
        if (t.syms == nullptr || loadBias == 0) return nullptr;
        for (size_t i = 0; i < t.count; i++) {
            const ElfW(Sym) &sym = t.syms[i];
            if (sym.st_shndx == SHN_UNDEF || sym.st_name >= t.strSize) continue;
            const char *symName = t.strs + sym.st_name;
            bool match;
            if (prefix) {
                match = strncmp(symName, name.c_str(), name.size()) == 0;
            } else {
                size_t len = strlen(symName);
                match = (len == name.size() && name == symName) ||
                        (len > name.size() &&
                         strncmp(symName, name.c_str(), name.size()) == 0 &&
                         symName[name.size()] == '.');
            }
            if (match) return reinterpret_cast<void *>(loadBias + sym.st_value);
        }
        return nullptr;
    }

    // Diagnostic: names in the debugdata symtab containing a needle,
    // to distinguish "inlined/absent" from "name variant" when a
    // supplied implementation has to be used (build-37 log).
    std::string debugNamesContaining(const std::string &needle) {
        load();
        std::string result;
        const Table &t = debugSymtab;
        if (t.syms == nullptr) return "no-debug-symtab";
        int found = 0;
        for (size_t i = 0; i < t.count && found < 4; i++) {
            const ElfW(Sym) &sym = t.syms[i];
            if (sym.st_name >= t.strSize) continue;
            const char *symName = t.strs + sym.st_name;
            if (strstr(symName, needle.c_str()) != nullptr) {
                if (!result.empty()) result += "|";
                result += symName;
                result += sym.st_shndx == SHN_UNDEF ? "(undef)" : "";
                found++;
            }
        }
        return result.empty() ? "absent-from-debugdata" : result;
    }

    void *lookup(const std::string &name, bool prefix = false,
                 std::string *source = nullptr) {
        load();
        if (void *a = lookupIn(symtab, name, prefix)) {
            if (source) *source = "elf symtab";
            return a;
        }
        if (void *a = lookupIn(debugSymtab, name, prefix)) {
            if (source) *source = "gnu_debugdata symtab";
            return a;
        }
        if (void *a = lookupIn(dynsym, name, prefix)) {
            if (source) *source = "elf dynsym";
            return a;
        }
        return nullptr;
    }
};
ElfArtResolver elfArt;

// Raw resolution without alias/supplied fallbacks (also used by the
// supplied SetEntryPointsToInterpreter to find the bridges).
void *resolveRawArtSymbol(const std::string &name, std::string *source = nullptr) {
    if (void *a = xdl_sym(artHandle, name.c_str(), nullptr)) {
        if (source) *source = "xdl_sym";
        return a;
    }
    if (void *a = xdl_dsym(artHandle, name.c_str(), nullptr)) {
        if (source) *source = "xdl_dsym";
        return a;
    }
    return elfArt.lookup(name, false, source);
}

// --- Supplied implementations (last resort) -------------------------
// On OPPO Android 13, ClassLinker::SetEntryPointsToInterpreter and
// JitCodeCache::GarbageCollectCache are hidden symbols: absent from
// .dynsym, .symtab stripped, and (if .gnu_debugdata is absent or
// debugdata cannot be read) unresolvable. LSPlant treats both as required
// and Init fails, so no module can hook at all. The resolver is ours,
// so as a last resort return BlackBox implementations with the exact
// ABI LSPlant expects:
//  - SetEntryPointsToInterpreter(ClassLinker* this, ArtMethod*):
//    AOSP body is one store: entry_point_from_quick_compiled_code_ =
//    IsNative ? GetQuickGenericJniStub() : GetQuickToInterpreterBridge().
//    Replicated below using the bridge symbols (dynsym globals
//    art_quick_to_interpreter_bridge / art_quick_generic_jni_trampoline
//    or the ClassLinker getters) and the Android 12+ ArtMethod layout
//    (access_flags_ at +4, entry point at +32 LP64 / +24 LP32).
//    If bridges cannot resolve, it degrades to a logged no-op
//    (deoptimization silently ineffective; hooking still works).
//  - GarbageCollectCache(JitCodeCache* this, Thread*): LSPlant hooks
//    it to MoveObsoleteMethods() before the real collection. A
//    supplied no-op means that hook never fires from ART; obsolete
//    backup code could in principle be reclaimed by a real code-cache
//    GC while a hook is installed. Prefer the DoCollection alias
//    below (real collection entry, hook fires on every collection);
//    no-op only if even DoCollection is unresolvable.
void suppliedSetEntryPointsToInterpreter(void *classLinker, void *method) {
    if (method == nullptr) return;
    // Bridge entry points: prefer the dynsym globals (the symbol IS
    // the bridge); fall back to ClassLinker getters, which are const
    // methods and must be called with the ClassLinker this-pointer
    // LSPlant passed us.
    using Getter = void *(*)(void *);
    static void *interpreterBridge = nullptr;
    static void *genericJniStub = nullptr;
    static Getter interpreterGetter = nullptr;
    static Getter genericJniGetter = nullptr;
    static bool bridgesTried = false;
    if (!bridgesTried) {
        bridgesTried = true;
        interpreterBridge = resolveRawArtSymbol("art_quick_to_interpreter_bridge");
        if (!interpreterBridge) {
            void *g = resolveRawArtSymbol(
                "_ZNK3art11ClassLinker27GetQuickToInterpreterBridgeEv");
            if (!g) g = resolveRawArtSymbol(
                "_ZN3art11ClassLinker27GetQuickToInterpreterBridgeEv");
            interpreterGetter = reinterpret_cast<Getter>(g);
        }
        genericJniStub = resolveRawArtSymbol("art_quick_generic_jni_trampoline");
        if (!genericJniStub) {
            void *g = resolveRawArtSymbol(
                "_ZNK3art11ClassLinker22GetQuickGenericJniStubEv");
            if (!g) g = resolveRawArtSymbol(
                "_ZN3art11ClassLinker22GetQuickGenericJniStubEv");
            genericJniGetter = reinterpret_cast<Getter>(g);
        }
        ALOGD("LSPlant supplied SetEntryPointsToInterpreter bridges: "
              "interpreter=%p getter=%p genericJni=%p getter=%p",
              interpreterBridge, reinterpret_cast<void *>(interpreterGetter),
              genericJniStub, reinterpret_cast<void *>(genericJniGetter));
    }
    auto *bytes = static_cast<uint8_t *>(method);
    uint32_t accessFlags;
    memcpy(&accessFlags, bytes + 4, sizeof(accessFlags));
    const bool isNative = (accessFlags & 0x0100u) != 0;  // kAccNative
    void *entry = isNative ? genericJniStub : interpreterBridge;
    if (entry == nullptr && classLinker != nullptr) {
        Getter getter = isNative ? genericJniGetter : interpreterGetter;
        if (getter != nullptr) entry = getter(classLinker);
    }
    if (entry == nullptr) {
        static std::atomic<bool> warned{false};
        if (!warned.exchange(true)) {
            ALOGE("LSPlant supplied SetEntryPointsToInterpreter: bridge "
                  "unresolved, deoptimization is a no-op");
        }
        return;
    }
#if defined(__LP64__)
    auto *entryField = reinterpret_cast<void **>(bytes + 32);
#else
    auto *entryField = reinterpret_cast<void **>(bytes + 24);
#endif
    __atomic_store_n(entryField, entry, __ATOMIC_RELEASE);
}

void suppliedGarbageCollectCache(void * /*jitCodeCache*/, void * /*thread*/) {
    // Intentionally empty; see comment above.
}

// --- Supplied Instrumentation implementations (last resort) --------
// Build-36: with SetEntryPointsToInterpreter supplied and
// GarbageCollectCache aliased, Init still failed on
// Instrumentation::InitializeMethodsCode(ArtMethod*, const void*) and
// Instrumentation::UpdateMethodsCodeToInterpreterEntryPoint(ArtMethod*)
// -- hidden symbols that only exist in the .gnu_debugdata symtab,
// which could not be decompressed (liblzma dlopen). The bundled XZ
// decoder above is the root fix; these supplied bodies only run if
// debugdata resolution still fails. LSPlant hooks both functions so
// it can keep hooked methods' entry points pointing at its backup /
// interpreter bridge when ART (re)initializes method code
// (deoptimization). If LSPlant hooks our supplied copies instead,
// ART never calls them, so that protection is absent -- same risk
// class as the supplied GarbageCollectCache no-op. The bodies
// replicate the AOSP entry-point stores so that if anything does
// call them (e.g. via the resolver address), behavior is sane:
//  - InitializeMethodsCode(this, method, quick_code): AOSP sets the
//    entry point to quick_code when no method-entry listeners are
//    registered (the common case; LSPlant's own hook intercepts the
//    real function for the listener case).
//  - UpdateMethodsCodeToInterpreterEntryPoint(this, method): AOSP
//    sets the entry point to the quick-to-interpreter bridge.
void storeMethodEntryPoint(void *method, const void *entry) {
    if (method == nullptr || entry == nullptr) return;
    auto *bytes = static_cast<uint8_t *>(method);
#if defined(__LP64__)
    auto *entryField = reinterpret_cast<const void **>(bytes + 32);
#else
    auto *entryField = reinterpret_cast<const void **>(bytes + 24);
#endif
    __atomic_store_n(entryField, entry, __ATOMIC_RELEASE);
}

void suppliedInitializeMethodsCode(void * /*instrumentation*/, void *method,
                                   const void *quickCode) {
    storeMethodEntryPoint(method, quickCode);
}

void suppliedUpdateMethodsCodeToInterpreterEntryPoint(void * /*instrumentation*/,
                                                      void *method) {
    // Reuse the supplied SetEntryPointsToInterpreter logic: it stores
    // the interpreter bridge (or generic JNI stub for native methods).
    suppliedSetEntryPointsToInterpreter(nullptr, method);
}

void *resolveArtSymbol(const std::string &name) {
    std::string source;
    if (void *a = resolveRawArtSymbol(name, &source)) {
        if (source.find("debugdata") != std::string::npos)
            recordStrategy(name, source);
        return a;
    }
    // Variant aliases across ART versions.
    std::vector<std::string> aliases;
    if (name.rfind("_ZNK3art11ClassLinker27SetEntryPointsToInterpreter", 0) == 0) {
        aliases.push_back("_ZN3art11ClassLinker27SetEntryPointsToInterpreterEPNS_9ArtMethodE");
    } else if (name.rfind("_ZN3art11ClassLinker27SetEntryPointsToInterpreter", 0) == 0) {
        aliases.push_back("_ZNK3art11ClassLinker27SetEntryPointsToInterpreterEPNS_9ArtMethodE");
    }
    if (name == "_ZN3art3jit12JitCodeCache19GarbageCollectCacheEPNS_6ThreadE") {
        // Android 15 removed/renamed GarbageCollectCache; upstream
        // LSPlant hooks DoCollection instead. Same (this, Thread*)
        // ABI; LSPlant's stub runs MoveObsoleteMethods() then calls
        // the backup, which is exactly the real collection body.
        aliases.push_back("_ZN3art3jit12JitCodeCache12DoCollectionEPNS_6ThreadE");
    }
    if (name.find("AdjustThreadVisibilityCounter") != std::string::npos &&
        !name.empty()) {
        // ssize_t is long on LP64, int on LP32; some ART builds differ.
        std::string alias = name;
        alias.back() = (alias.back() == 'l') ? 'i' : 'l';
        aliases.push_back(alias);
    }
    for (const std::string &alias : aliases) {
        std::string aliasSource;
        if (void *a = resolveRawArtSymbol(alias, &aliasSource)) {
            recordStrategy(name, "alias " + alias + " (" + aliasSource + ")");
            return a;
        }
    }
    // Supplied implementations, last resort (see above).
    if (name.find("SetEntryPointsToInterpreter") != std::string::npos) {
        recordStrategy(name, "supplied BlackBox implementation; debugdata names: " +
                elfArt.debugNamesContaining("SetEntryPointsToInterpreter"));
        return reinterpret_cast<void *>(&suppliedSetEntryPointsToInterpreter);
    }
    if (name == "_ZN3art3jit12JitCodeCache19GarbageCollectCacheEPNS_6ThreadE") {
        recordStrategy(name, "supplied no-op (DoCollection also missing)");
        return reinterpret_cast<void *>(&suppliedGarbageCollectCache);
    }
    if (name == "_ZN3art15instrumentation15Instrumentation21InitializeMethodsCodeEPNS_9ArtMethodEPKv") {
        recordStrategy(name, "supplied BlackBox implementation; debugdata names: " +
                elfArt.debugNamesContaining("InitializeMethodsCode"));
        return reinterpret_cast<void *>(&suppliedInitializeMethodsCode);
    }
    if (name == "_ZN3art15instrumentation15Instrumentation40UpdateMethodsCodeToInterpreterEntryPointEPNS_9ArtMethodE") {
        recordStrategy(name, "supplied BlackBox implementation (debugdata unresolved)");
        return reinterpret_cast<void *>(
            &suppliedUpdateMethodsCodeToInterpreterEntryPoint);
    }
    return nullptr;
}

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
        char buf[96];
        snprintf(buf, sizeof(buf), "target=%p result=%d errno=%d", target, result, errno);
        lsplantDobbyFailures.emplace_back(buf);
        return nullptr;
    }
    return backup;
}

std::string buildLsPlantErrorDetail() {
    std::string detail = "lsplant::Init returned false";
    std::string fatal;
    std::string optional;
    for (const auto &miss : lsplantMisses) {
        std::string &dst = isOptionalArtSymbol(miss) ? optional : fatal;
        if (!dst.empty()) dst += ", ";
        dst += miss;
    }
    if (!fatal.empty()) detail += "; missing symbols: [" + fatal + "]";
    if (!optional.empty()) detail += "; optional missing: [" + optional + "]";
    if (!lsplantDobbyFailures.empty()) {
        detail += "; dobby failures: [";
        for (size_t i = 0; i < lsplantDobbyFailures.size(); i++) {
            if (i) detail += ", ";
            detail += lsplantDobbyFailures[i];
        }
        detail += "]";
    }
    if (!lsplantStrategies.empty()) {
        detail += "; resolved via: [";
        for (size_t i = 0; i < lsplantStrategies.size(); i++) {
            if (i) detail += ", ";
            detail += lsplantStrategies[i];
        }
        detail += "]";
    }
    detail += "; " + elfArt.diag;
    if (detail.size() > 1800) detail.resize(1800);
    return detail;
}

bool initializeLsPlant(JNIEnv *env) {
    std::lock_guard<std::mutex> lock(lsplantInitMutex);
    if (lsplantInitialized) return true;
    lsplantInitAttempts++;
    if (lsplantInitAttempts > 1 && !lsplantFirstError.empty()) {
        // lsplant::Init caches its first result; a retry cannot succeed
        // in this process and reports no new misses. Keep first detail.
        lsplantLastError = lsplantFirstError;
        return false;
    }
    lsplantMisses.clear();
    lsplantDobbyFailures.clear();
    lsplantStrategies.clear();
    if (env->ExceptionCheck()) {
        ALOGE("LSPlant init: clearing pending JNI exception before Init");
        env->ExceptionClear();
    }
    if (artHandle == nullptr) {
        artHandle = xdl_open("libart.so", XDL_DEFAULT);
    }
    if (artHandle == nullptr) {
        lsplantLastError = "xdl_open(libart.so) failed; " + elfArt.diag;
        lsplantFirstError = lsplantLastError;
        ALOGE("Unable to open libart for LSPlant (attempt %d)", lsplantInitAttempts);
        return false;
    }
    elfArt.load();
    lsplant::InitInfo info;
    info.inline_hooker = lsplantInlineHook;
    info.inline_unhooker = [](void *function) {
        return DobbyDestroy(function) == RT_SUCCESS;
    };
    info.art_symbol_resolver = [](std::string_view symbol) {
        const std::string name(symbol);
        void *address = resolveArtSymbol(name);
        if (address == nullptr) {
            lsplantMisses.push_back(name);
            ALOGE("LSPlant: libart symbol not found%s: %s",
                  isOptionalArtSymbol(name) ? " (optional)" : "", name.c_str());
        }
        return address;
    };
    info.art_symbol_prefix_resolver = [](std::string_view prefix) {
        const std::string name(prefix);
        void *address = xdl_dsym_prefix(artHandle, name.c_str(), nullptr);
        if (address == nullptr) address = elfArt.lookup(name, true);
        if (address == nullptr) address = resolveArtSymbol(name);
        if (address == nullptr) {
            lsplantMisses.push_back("prefix:" + name);
            ALOGE("LSPlant: libart symbol prefix not found: %s", name.c_str());
        }
        return address;
    };
    lsplantInitialized = lsplant::Init(env, info);
    if (!lsplantInitialized) {
        lsplantLastError = buildLsPlantErrorDetail();
        lsplantFirstError = lsplantLastError;
        ALOGE("LSPlant initialization failed (attempt %d): %s",
              lsplantInitAttempts, lsplantLastError.c_str());
    } else {
        ALOGD("LSPlant initialized (attempt %d, optional misses=%zu, dobby failures=%zu)",
              lsplantInitAttempts, lsplantMisses.size(), lsplantDobbyFailures.size());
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
    if (initializeLsPlant(env)) {
        // Report non-trivial resolution strategies in the activation
        // log; plain "ok" when everything resolved normally.
        std::string detail = "ok (" + elfArt.diag;
        if (!lsplantStrategies.empty()) {
            detail += "; resolved via: [";
            for (size_t i = 0; i < lsplantStrategies.size(); i++) {
                if (i) detail += ", ";
                detail += lsplantStrategies[i];
            }
            detail += "]";
        }
        detail += ")";
        if (detail.size() > 1800) detail.resize(1800);
        return env->NewStringUTF(detail.c_str());
    }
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
    if (backup != nullptr && !lsplantFirstHookLogged.exchange(true)) {
        ALOGD("LSPlant first method hook installed successfully");
    }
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
