// Thor frame generation: Zygisk part of Thor Tuner. For a game with frame generation on (gov_user.prop <pkg>.fg = 2|3|4)
// it makes that one process load the lsfg-vk Vulkan layer, the way GameHub does it, without touching any other app:
//  - Android's Vulkan loader loads debug layers only into "dumpable" processes (GraphicsEnv::isDebuggable() is exactly
//    prctl(PR_GET_DUMPABLE) on Android 13), so the game is made dumpable;
//  - GraphicsEnv's layer path is first-set-wins, so it is set to /system/lib64 (the module puts the layer there) before
//    the app's own code runs, and the layer is named via setDebugLayers;
//  - lsfg-vk reads its settings from LSFG_* environment variables; Lossless.dll (user supplied, never shipped) is handed
//    over by the root companion and kept in a memfd, so the game needs no access to /data/adb.
#include <jni.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <android/log.h>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>
#include "zygisk.hpp"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ThorFG", __VA_ARGS__)
static const char* DLLS[] = {"/data/adb/thor_tuner/Lossless.dll", "/data/media/0/Download/Lossless.dll", "/data/media/0/Lossless.dll"}; // same list as ThorGov.FG_DLL
static const char* PROP = "/data/adb/thor_tuner/gov_user.prop";
static const char* LAYER_SO = "/system/lib64/liblsfg-vk.so";
static const char* LEARN = "/data/adb/thor_tuner/gov_learn.prop";

static bool rdAll(int fd, void* b, size_t n) { auto* p = (char*) b; while (n) { ssize_t r = read(fd, p, n); if (r <= 0) return false; p += r; n -= r; } return true; }
static bool wrAll(int fd, const void* b, size_t n) { auto* p = (const char*) b; while (n) { ssize_t r = write(fd, p, n); if (r <= 0) return false; p += r; n -= r; } return true; }
static bool sendStr(int fd, const std::string& s) { uint32_t n = s.size(); return wrAll(fd, &n, 4) && wrAll(fd, s.data(), n); }
static bool recvStr(int fd, std::string& s, uint32_t max) { uint32_t n; if (!rdAll(fd, &n, 4) || n > max) return false; s.resize(n); return rdAll(fd, s.data(), n); }

// gov_user.prop value for "<pkg>.<key>", or def (Thor Manager writes <pkg>.fg = 2|3|4 and <pkg>.fgq = bal|eco, max = no line)
static std::string prop(const std::string& all, const std::string& pkg, const char* key, const char* def) {
    std::string k = pkg + "." + key + "=";
    for (size_t i = 0; i < all.size();) {
        size_t e = all.find('\n', i); if (e == std::string::npos) e = all.size();
        if (all.compare(i, k.size(), k) == 0) { std::string v = all.substr(i + k.size(), e - i - k.size()); while (!v.empty() && (v.back() == '\r' || v.back() == ' ')) v.pop_back(); return v; }
        i = e + 1;
    }
    return def;
}
static std::string readFile(const char* p, size_t max) {
    std::string s; int fd = open(p, O_RDONLY | O_CLOEXEC); if (fd < 0) return s;
    char b[8192]; ssize_t r; while ((r = read(fd, b, sizeof b)) > 0 && s.size() <= max) s.append(b, r); close(fd);
    if (s.size() > max) s.clear(); // over the limit = not used (a cut-off copy over 64 MB was rejected by the receiver: frame gen silently off)
    return s;
}

// root companion: package -> "" (off) or env lines, then the DLL bytes (empty for ZeroFG)
// <pkg>.fge: lsfg (Lossless Scaling, needs the user's DLL) | zerofg (free); no line = Lossless when a DLL is there, else ZeroFG
static void companion(int fd) {
    std::string pkg, env, dll;
    if (!recvStr(fd, pkg, 512)) return;
    std::string all = readFile(PROP, 1 << 20), fg = prop(all, pkg, "fg", "off"), eng = prop(all, pkg, "fge", "auto");
    if (!(fg == "2" || fg == "3" || fg == "4") || access(LAYER_SO, R_OK) != 0) { sendStr(fd, env) && sendStr(fd, dll); return; }
    std::string q = prop(all, pkg, "fgq", "max");
    // a Windows DLL (MZ header) over 1 MB: anything else named Lossless.dll (a download page, a cut-off copy) is skipped, not handed to the layer
    if (eng != "zerofg") for (const char* p : DLLS) { dll = readFile(p, 64 << 20); if (dll.size() > 1 << 20 && dll.compare(0, 2, "MZ") == 0) break; dll.clear(); }
    if (dll.size() > 1 << 20) // Max: full-res motion; Balanced: 75%; Eco: half + lsfg performance mode
        env = "LSFG_MULTIPLIER=" + fg + "\nLSFG_FLOW_SCALE=" + (q == "eco" ? "0.50" : q == "bal" ? "0.75" : "1.00") + "\nLSFG_PERFORMANCE_MODE=" + (q == "eco" ? "1" : "0")
            + "\nLSFG_HDR_MODE=0\nLSFG_EXPERIMENTAL_PRESENT_MODE=fifo\n";
    else if (eng != "lsfg") { // ZeroFG: always ReallyZero (economy engine). Zero / Zero light crash the Thor's stock Adreno shader compiler (2026-12-12)
        dll.clear();
        std::string be = prop(all, pkg, "fgzb", "compat"); // ZeroFG backend override (testing)
        if (be != "auto" && be != "modern" && be != "qcom") be = "compat";
        env = "LSFG_ENGINE=zerofg\nLSFG_ZEROFG_BACKEND=" + be + "\nLSFG_ZEROFG_MODE=really\nLSFG_MULTIPLIER=" + fg
            + "\nLSFG_HDR_MODE=0\nLSFG_EXPERIMENTAL_PRESENT_MODE=fifo\n";
    } else dll.clear(); // Lossless picked but no DLL: off
    // OpenGL ES game: run its GL on ANGLE (GLES over Vulkan; the firmware ships it in /vendor/lib64/egl) so the Vulkan layer sees its frames.
    // <pkg>.fgangle: 1 always, 0 never, no line = when the governor learned the game as OpenGL ES (gov_learn.prop <pkg>.api)
    std::string ang = prop(all, pkg, "fgangle", "auto");
    if (!env.empty() && (ang == "1" || ang == "auto" && prop(readFile(LEARN, 4 << 20), pkg, "api", "") == "OpenGL ES")) env += "THOR_ANGLE=1\n";
    if (prop(all, pkg, "fgdbg", "") == "angleonly") env += "THOR_NOLAYER=1\n"; // testing: ANGLE without the frame-gen layer
    sendStr(fd, env) && sendStr(fd, dll);
}

class ThorFg : public zygisk::ModuleBase {
    zygisk::Api* api = nullptr; JNIEnv* env = nullptr;
    std::string pkg, dataDir, cfg, dll;
public:
    void onLoad(zygisk::Api* a, JNIEnv* e) override { api = a; env = e; }
    void preAppSpecialize(zygisk::AppSpecializeArgs* args) override {
        api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY); // nothing hooked: unload from every app once done
        const char* n = args->nice_name ? env->GetStringUTFChars(args->nice_name, nullptr) : nullptr;
        if (n) { pkg = n; env->ReleaseStringUTFChars(args->nice_name, n); }
        const char* d = args->app_data_dir ? env->GetStringUTFChars(args->app_data_dir, nullptr) : nullptr;
        if (d) { dataDir = d; env->ReleaseStringUTFChars(args->app_data_dir, d); }
        if (pkg.empty() || dataDir.empty() || pkg.find(':') != std::string::npos) return; // main process of an app only
        int fd = api->connectCompanion(); if (fd < 0) return;
        if (!(sendStr(fd, pkg) && recvStr(fd, cfg, 4096) && recvStr(fd, dll, 64 << 20))) cfg.clear();
        close(fd);
        if (cfg.empty()) dll.clear();
    }
    void postAppSpecialize(const zygisk::AppSpecializeArgs*) override {
        if (cfg.empty()) return;
        std::string tmp = dataDir + "/cache"; mkdir(tmp.c_str(), 0771);
        std::string probe = tmp + "/lsfg-vk_last"; int t = open(probe.c_str(), O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
        if (t < 0) { LOGI("%s: cache dir not writable, frame generation off", pkg.c_str()); return; } // lsfg-vk would exit() without it
        close(t);
        if (cfg.find("LSFG_ENGINE=zerofg") != std::string::npos) { // crash guard (zfg.cpp): died building ZeroFG last time = skip it here
            std::string mk = tmp + "/zerofg_init", bad = tmp + "/zerofg_failed";
            if (access(mk.c_str(), F_OK) == 0) rename(mk.c_str(), bad.c_str());
            if (access(bad.c_str(), F_OK) == 0) { LOGI("%s: ZeroFG crashed this game before, frame generation off", pkg.c_str()); return; }
        }
        if (cfg.find("THOR_ANGLE=1") != std::string::npos) { // crash guard: angle_try is cleared by ThorGov once the game draws >= 10 fps for 8 s; still here = it died under ANGLE
            std::string mk = tmp + "/angle_try", bad = tmp + "/angle_failed";
            if (access(mk.c_str(), F_OK) == 0) rename(mk.c_str(), bad.c_str());
            if (access(bad.c_str(), F_OK) == 0) { LOGI("%s: crashed under ANGLE before, frame generation off", pkg.c_str()); return; }
            int f = open(mk.c_str(), O_WRONLY | O_CREAT | O_CLOEXEC, 0600); if (f >= 0) close(f);
        }
        int lg = open((tmp + "/lsfg.log").c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600); // lsfg-vk logs to stderr only
        if (lg >= 0) { dup2(lg, 2); close(lg); }
        int m = -1;
        if (!dll.empty()) { // Lossless: the DLL in a memfd (the game can't read /data/adb); no CLOEXEC: harmless for helpers
            m = syscall(__NR_memfd_create, "Lossless.dll", 0);
            if (m < 0 || !wrAll(m, dll.data(), dll.size())) { if (m >= 0) close(m); return; }
            std::string().swap(dll);
        }
        void* g = dlopen("libgraphicsenv.so", RTLD_NOW | RTLD_NOLOAD); if (!g) g = dlopen("libgraphicsenv.so", RTLD_NOW);
        auto inst = g ? (void* (*)()) dlsym(g, "_ZN7android11GraphicsEnv11getInstanceEv") : nullptr;
        auto setPaths = g ? (void (*)(void*, void*, std::string)) dlsym(g, "_ZN7android11GraphicsEnv13setLayerPathsEPNS_21NativeLoaderNamespaceENSt3__112basic_stringIcNS3_11char_traitsIcEENS3_9allocatorIcEEEE") : nullptr;
        auto setLayers = g ? (void (*)(void*, std::string)) dlsym(g, "_ZN7android11GraphicsEnv14setDebugLayersENSt3__112basic_stringIcNS1_11char_traitsIcEENS1_9allocatorIcEEEE") : nullptr;
        if (!inst || !setPaths || !setLayers) { LOGI("GraphicsEnv symbols missing"); if (m >= 0) close(m); return; }
        for (size_t i = 0; i < cfg.size();) { size_t e = cfg.find('\n', i), q = cfg.find('=', i); if (e == std::string::npos || q > e) break;
            setenv(cfg.substr(i, q - i).c_str(), cfg.substr(q + 1, e - q - 1).c_str(), 1); i = e + 1; }
        setenv("LSFG_LEGACY", "1", 1); setenv("TMPDIR", tmp.c_str(), 1);
        setenv("LSFG_CONFIG", (tmp + "/lsfg-vk.toml").c_str(), 1); // default is /etc/lsfg-vk (read-only): config parse fails and the layer stays off
        if (m >= 0) setenv("LSFG_DLL_PATH", ("/proc/self/fd/" + std::to_string(m)).c_str(), 1);
        // libc++ std::string: NDK (std::__ndk1) and platform (std::__1) share the layout; passed by hidden reference
        void* ge = inst(); if (!getenv("THOR_NOLAYER")) { setPaths(ge, nullptr, std::string("/system/lib64")); setLayers(ge, std::string("VK_LAYER_LS_frame_generation")); }
        bool angle = getenv("THOR_ANGLE") != nullptr;
        if (angle) { // first setAngleInfo wins (mUseAngle set): ours runs before the app's GraphicsEnvironment.setup. Namespace = ANGLE's folder only: its deps (libc, liblog, libnativewindow...) are already loaded and shared; a /system/lib64 path loaded second copies and crashed melonDS
            auto setAngle = (void (*)(void*, std::string, std::string, std::string, std::vector<std::string>)) dlsym(g, "_ZN7android11GraphicsEnv12setAngleInfoENSt3__112basic_stringIcNS1_11char_traitsIcEENS1_9allocatorIcEEEES7_S7_NS1_6vectorIS7_NS5_IS7_EEEE");
            if (setAngle && access("/vendor/lib64/egl/libGLESv2_angle.so", R_OK) == 0) setAngle(ge, std::string("/vendor/lib64/egl"), pkg, std::string("angle"), std::vector<std::string>());
            else { angle = false; LOGI("%s: ANGLE not available", pkg.c_str()); }
        }
        prctl(PR_SET_DUMPABLE, 1, 0, 0, 0);
        LOGI("%s: frame generation on (%sx, %s%s)", pkg.c_str(), getenv("LSFG_MULTIPLIER"), m >= 0 ? "Lossless" : "ZeroFG", angle ? ", OpenGL via ANGLE" : "");
        if (angle) { static const char msg[] = "thorfg: OpenGL ES via ANGLE (Vulkan)\n"; write(2, msg, sizeof msg - 1); }
    }
};

REGISTER_ZYGISK_MODULE(ThorFg)
REGISTER_ZYGISK_COMPANION(companion)
