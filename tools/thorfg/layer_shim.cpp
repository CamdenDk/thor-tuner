// Android entry points for the lsfg-vk layer. Android's Vulkan loader finds layers as lib VkLayer*.so files and
// asks them for their properties via exported vkEnumerate* functions (no JSON manifests). lsfg-vk's own copy of volk
// already uses those names as globals, so this shim exports them and forwards to liblsfg-vk.so next to it.
#include <vulkan/vulkan.h>
#include <dlfcn.h>
#include <string.h>
#include <android/log.h>

#define EXPORT extern "C" __attribute__((visibility("default")))
static const char NAME[] = "VK_LAYER_LS_frame_generation";
static PFN_vkGetInstanceProcAddr gipa; static PFN_vkGetDeviceProcAddr gdpa;

static bool load() {
    if (gipa) return true;
    void* h = dlopen("/system/lib64/liblsfg-vk.so", RTLD_NOW | RTLD_LOCAL); // runs lsfg-vk's constructor: reads LSFG_* env, extracts shaders
    if (!h) { __android_log_print(ANDROID_LOG_ERROR, "ThorFG", "dlopen: %s", dlerror()); return false; }
    gipa = (PFN_vkGetInstanceProcAddr) dlsym(h, "layer_vkGetInstanceProcAddr");
    gdpa = (PFN_vkGetDeviceProcAddr) dlsym(h, "layer_vkGetDeviceProcAddr");
    return gipa && gdpa;
}
static VkResult props(uint32_t* n, VkLayerProperties* p) {
    if (!p) { *n = 1; return VK_SUCCESS; }
    if (*n < 1) return VK_INCOMPLETE;
    memset(p, 0, sizeof *p); strcpy(p->layerName, NAME); strcpy(p->description, "Lossless Scaling frame generation (lsfg-vk)");
    p->specVersion = VK_API_VERSION_1_3; p->implementationVersion = 1; *n = 1; return VK_SUCCESS;
}
static VkResult exts(const char* layer, uint32_t* n) {
    if (layer && !strcmp(layer, NAME)) { *n = 0; return VK_SUCCESS; }
    return VK_ERROR_LAYER_NOT_PRESENT;
}
EXPORT VkResult vkEnumerateInstanceLayerProperties(uint32_t* n, VkLayerProperties* p) { return props(n, p); }
EXPORT VkResult vkEnumerateDeviceLayerProperties(VkPhysicalDevice, uint32_t* n, VkLayerProperties* p) { return props(n, p); }
EXPORT VkResult vkEnumerateInstanceExtensionProperties(const char* l, uint32_t* n, VkExtensionProperties*) { return exts(l, n); }
EXPORT VkResult vkEnumerateDeviceExtensionProperties(VkPhysicalDevice, const char* l, uint32_t* n, VkExtensionProperties*) { return exts(l, n); }
EXPORT PFN_vkVoidFunction VK_LAYER_LS_frame_generationGetInstanceProcAddr(VkInstance i, const char* f) { return load() ? gipa(i, f) : nullptr; }
EXPORT PFN_vkVoidFunction VK_LAYER_LS_frame_generationGetDeviceProcAddr(VkDevice d, const char* f) { return load() ? gdpa(d, f) : nullptr; }
