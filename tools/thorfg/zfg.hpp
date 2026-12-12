// ZeroFG (Apache-2.0, github.com/hy300leosquizz-ctrl/ZeroFG) as a second frame generation engine inside lsfg-vk's
// Android single-device path: same frame copies, pacing and presents, only the generated frames come from ZeroFG.
// Free: needs no Lossless.dll. Picked with LSFG_ENGINE=zerofg (set by the Thor Tuner Zygisk loader).
#pragma once
#include <vulkan/vulkan_core.h>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <vector>

namespace ZFG {
    inline bool on() { static const bool v = [] { const char* e = std::getenv("LSFG_ENGINE"); return e && !std::strcmp(e, "zerofg"); }(); return v; }
    // what the layer enabled on the game's device (hooks.cpp), handed to ZeroFG as its Capabilities
    void setDeviceFacts(uint32_t apiVersion, bool synchronization2, bool storageExtendedFormats, bool float16);
    void initializeExternal(PFN_vkGetInstanceProcAddr gipa, VkInstance instance, VkPhysicalDevice physicalDevice,
        VkDevice device, uint32_t queueFamilyIdx, VkQueue queue, uint64_t generationCount);
    // in0/in1 are written alternately (frame 0 -> in0), outN get the generated frames; all stay in GENERAL layout
    int32_t createContextFromImages(VkImage in0, VkImage in1, const std::vector<VkImage>& outN, VkExtent2D extent, VkFormat format);
    void presentContext(int32_t id); // records + submits the generation on the queue, after the frame copy
    void deleteContext(int32_t id);
    void finalize();
}
