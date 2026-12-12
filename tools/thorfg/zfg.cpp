// ZeroFG engine for lsfg-vk's Android single-device path (see zfg.hpp). Thor Tuner code, MIT; ZeroFG itself is
// used under Apache-2.0 (third_party/zerofg, NOTICE in the module).
#include "zfg.hpp"
#include "layer.hpp"
#include "common/exception.hpp"
#include "zerofg/zerofg.h"

#include <cstdio>
#include <iostream>
#include <memory>
#include <string>
#include <unordered_map>

namespace {
    struct Ctx {
        std::unique_ptr<zerofg::Interpolator> zi;
        VkImage in[2]{}; VkImageView inV[2]{};
        std::vector<VkImage> out; std::vector<VkImageView> outV;
        VkFormat fmt{}; VkExtent2D ext{};
        VkCommandPool pool{}; VkCommandBuffer cb[2]{}; VkFence fence[2]{};
        uint64_t n = 0; bool warned = false;
    };
    PFN_vkGetInstanceProcAddr g_gipa; VkInstance g_inst; VkPhysicalDevice g_phys; VkDevice g_dev; VkQueue g_queue;
    uint32_t g_qf, g_api = VK_API_VERSION_1_0; uint64_t g_gens = 1; bool g_sync2, g_storageExt, g_f16;
    PFN_vkCreateImageView pCreateImageView; PFN_vkDestroyImageView pDestroyImageView;
    std::unordered_map<int32_t, std::unique_ptr<Ctx>> g_ctx; int32_t g_next = 1;
    constexpr VkImageUsageFlags kUsage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
        | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT; // what context.cpp creates them with

    zerofg::Mode mode() { const char* m = std::getenv("LSFG_ZEROFG_MODE"); return m && !std::strcmp(m, "really") ? zerofg::Mode::kReallyZero : zerofg::Mode::kZero; }
    // LSFG_ZEROFG_BACKEND: compat (default: the Thor's stock Adreno compiler crashed building Auto's pipelines) | auto | modern | qcom
    zerofg::Backend backend() { const char* b = std::getenv("LSFG_ZEROFG_BACKEND"); if (!b) return zerofg::Backend::kCompat;
        return !std::strcmp(b, "auto") ? zerofg::Backend::kAuto : !std::strcmp(b, "modern") ? zerofg::Backend::kModern : !std::strcmp(b, "qcom") ? zerofg::Backend::kQcom : zerofg::Backend::kCompat; }
    // crash guard: a driver crash while building pipelines can't be caught, so a marker sits in the cache dir meanwhile;
    // the Zygisk loader finds it at the next launch and skips frame generation for that game (zerofg_failed)
    std::string marker() { const char* t = std::getenv("TMPDIR"); return t ? std::string(t) + "/zerofg_init" : std::string(); }
    uint32_t zeroOptions() { const char* m = std::getenv("LSFG_ZEROFG_MODE"); return m && !std::strcmp(m, "light") ? zerofg::kZeroLight : 0; }

    zerofg::Capabilities caps() {
        zerofg::Capabilities c;
        c.effective_api_version = g_api; c.synchronization2_enabled = g_sync2;
        c.shader_storage_image_extended_formats_enabled = g_storageExt; c.shader_float16_supported = c.shader_float16_enabled = g_f16;
        auto props2 = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties2>(g_gipa(g_inst, "vkGetPhysicalDeviceProperties2"));
        if (props2) { // optional: lets ZeroFG pick its subgroup fast path
            VkPhysicalDeviceSubgroupProperties sg{.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES};
            VkPhysicalDeviceProperties2 p{.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &sg};
            props2(g_phys, &p);
            c.subgroup_size = c.subgroup_min_size = c.subgroup_max_size = sg.subgroupSize;
            c.subgroup_supported_stages = sg.supportedStages; c.subgroup_supported_operations = sg.supportedOperations;
        }
        return c;
    }
    zerofg::Image img(VkImage i, VkImageView v, const Ctx& c, uint64_t seq) {
        zerofg::Image z; z.image = i; z.view = v; z.layout = VK_IMAGE_LAYOUT_GENERAL; z.format = c.fmt;
        z.width = c.ext.width; z.height = c.ext.height; z.usage = kUsage; z.sequence = seq; return z;
    }
    VkImageView view(VkImage i, VkFormat f) {
        VkImageViewCreateInfo ci{.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = i, .viewType = VK_IMAGE_VIEW_TYPE_2D, .format = f,
            .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1}};
        VkImageView v{}; VkResult r = pCreateImageView(g_dev, &ci, nullptr, &v);
        if (r != VK_SUCCESS) throw LSFG::vulkan_error(r, "ZeroFG: vkCreateImageView");
        return v;
    }
    void barrier(VkCommandBuffer cb) { // everything before (frame copy) visible to ZeroFG, and its writes to the copies after
        VkMemoryBarrier mb{.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER, .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT};
        Layer::ovkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 1, &mb, 0, nullptr, 0, nullptr);
    }
    void destroy(Ctx& c) {
        for (VkFence f : c.fence) if (f) { Layer::ovkWaitForFences(g_dev, 1, &f, VK_TRUE, 1'000'000'000ull); Layer::ovkDestroyFence(g_dev, f, nullptr); }
        c.zi.reset();
        if (c.pool) Layer::ovkDestroyCommandPool(g_dev, c.pool, nullptr);
        for (VkImageView v : c.inV) if (v) pDestroyImageView(g_dev, v, nullptr);
        for (VkImageView v : c.outV) if (v) pDestroyImageView(g_dev, v, nullptr);
    }
}

namespace ZFG {
    void setDeviceFacts(uint32_t api, bool sync2, bool storageExt, bool f16) { g_api = api; g_sync2 = sync2; g_storageExt = storageExt; g_f16 = f16; }

    void initializeExternal(PFN_vkGetInstanceProcAddr gipa, VkInstance inst, VkPhysicalDevice phys, VkDevice dev,
            uint32_t qf, VkQueue q, uint64_t gens) {
        g_gipa = gipa; g_inst = inst; g_phys = phys; g_dev = dev; g_qf = qf; g_queue = q; g_gens = gens;
        pCreateImageView = reinterpret_cast<PFN_vkCreateImageView>(Layer::ovkGetDeviceProcAddr(dev, "vkCreateImageView"));
        pDestroyImageView = reinterpret_cast<PFN_vkDestroyImageView>(Layer::ovkGetDeviceProcAddr(dev, "vkDestroyImageView"));
        if (!pCreateImageView || !pDestroyImageView) throw LSFG::vulkan_error(VK_ERROR_INITIALIZATION_FAILED, "ZeroFG: image view entry points");
    }

    int32_t createContextFromImages(VkImage in0, VkImage in1, const std::vector<VkImage>& outN, VkExtent2D ext, VkFormat fmt) {
        auto c = std::make_unique<Ctx>(); c->fmt = fmt; c->ext = ext; c->in[0] = in0; c->in[1] = in1; c->out = outN;
        try {
            zerofg::CreateInfo ci;
            ci.vulkan = {g_inst, g_phys, g_dev, g_gipa, nullptr};
            ci.mode = mode(); ci.zero_options = ci.mode == zerofg::Mode::kZero ? zeroOptions() : 0;
            ci.capabilities = caps();
            ci.frame_context_count = static_cast<uint32_t>(std::max<size_t>(3, 2 * outN.size())); // 2 submissions in flight x generated frames
            zerofg::Status st = zerofg::Status::kUnsupported;
            const std::string mk = marker(); if (!mk.empty()) { FILE* f = std::fopen(mk.c_str(), "w"); if (f) std::fclose(f); }
            for (auto be : {backend(), zerofg::Backend::kCompat}) { // the docs' fallback: Compat uses no optional feature
                ci.backend = be; c->zi = zerofg::Interpolator::Create(ci, &st);
                if (c->zi && (st = c->zi->Resize(ext.width, ext.height, fmt, fmt)) == zerofg::Status::kSuccess) break;
                c->zi.reset();
            }
            if (!mk.empty()) std::remove(mk.c_str());
            if (!c->zi) throw LSFG::vulkan_error(VK_ERROR_FEATURE_NOT_PRESENT, "ZeroFG cannot run here (status " + std::to_string(static_cast<int>(st)) + ")");
            for (int i = 0; i < 2; i++) c->inV[i] = view(c->in[i], fmt);
            for (VkImage o : outN) c->outV.push_back(view(o, fmt));
            VkCommandPoolCreateInfo pci{.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, .queueFamilyIndex = g_qf};
            VkResult r = Layer::ovkCreateCommandPool(g_dev, &pci, nullptr, &c->pool);
            if (r != VK_SUCCESS) throw LSFG::vulkan_error(r, "ZeroFG: command pool");
            VkCommandBufferAllocateInfo ai{.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, .commandPool = c->pool, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY, .commandBufferCount = 2};
            if ((r = Layer::ovkAllocateCommandBuffers(g_dev, &ai, c->cb)) != VK_SUCCESS) throw LSFG::vulkan_error(r, "ZeroFG: command buffers");
            for (VkCommandBuffer b : c->cb) Layer::ovkSetDeviceLoaderData(g_dev, b); // layer-made dispatchable handles need the loader's table
            VkFenceCreateInfo fci{.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, .flags = VK_FENCE_CREATE_SIGNALED_BIT};
            for (VkFence& f : c->fence) if ((r = Layer::ovkCreateFence(g_dev, &fci, nullptr, &f)) != VK_SUCCESS) throw LSFG::vulkan_error(r, "ZeroFG: fence");
        } catch (...) { destroy(*c); throw; }
        std::cerr << "lsfg-vk: ZeroFG " << (mode() == zerofg::Mode::kReallyZero ? "ReallyZero" : zeroOptions() ? "Zero light" : "Zero")
            << " context " << ext.width << "x" << ext.height << ", " << outN.size() << " generated per real frame\n";
        int32_t id = g_next++; g_ctx[id] = std::move(c); return id;
    }

    void presentContext(int32_t id) {
        auto it = g_ctx.find(id); if (it == g_ctx.end()) return;
        Ctx& c = *it->second; const uint64_t n = c.n++; const int slot = static_cast<int>(n % 2);
        if (Layer::ovkWaitForFences(g_dev, 1, &c.fence[slot], VK_TRUE, 500'000'000ull) != VK_SUCCESS) // the same watchdog as the frame copy
            throw LSFG::vulkan_error(VK_TIMEOUT, "ZeroFG: generation still running");
        Layer::ovkResetFences(g_dev, 1, &c.fence[slot]);
        VkCommandBuffer cb = c.cb[slot];
        VkCommandBufferBeginInfo bi{.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
        Layer::ovkBeginCommandBuffer(cb, &bi);
        barrier(cb);
        const int cur = static_cast<int>(n % 2); // context.cpp copies frame k into in[k % 2]
        // first frame has no pair yet: both sides the same real frame (an unknown sequence = full record)
        zerofg::Image a = n ? img(c.in[cur ^ 1], c.inV[cur ^ 1], c, n) : img(c.in[cur], c.inV[cur], c, 0);
        zerofg::Image b = img(c.in[cur], c.inV[cur], c, n ? n + 1 : 0);
        const size_t g = c.out.size();
        for (size_t i = 0; i < g; i++) {
            zerofg::Status st = c.zi->Interpolate(cb, static_cast<uint32_t>(slot * g + i), a, b,
                static_cast<float>(i + 1) / static_cast<float>(g + 1), img(c.out[i], c.outV[i], c, 0));
            if (st != zerofg::Status::kSuccess && !c.warned) { c.warned = true; std::cerr << "lsfg-vk: ZeroFG Interpolate failed (status " << static_cast<int>(st) << ")\n"; }
        }
        barrier(cb);
        Layer::ovkEndCommandBuffer(cb);
        VkSubmitInfo si{.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cb};
        VkResult r = Layer::ovkQueueSubmit(g_queue, 1, &si, c.fence[slot]); // same queue: ordered after the copy, before the presents
        if (r != VK_SUCCESS) throw LSFG::vulkan_error(r, "ZeroFG: submit");
    }

    void deleteContext(int32_t id) { auto it = g_ctx.find(id); if (it == g_ctx.end()) return; destroy(*it->second); g_ctx.erase(it); }
    void finalize() { for (auto& [id, c] : g_ctx) destroy(*c); g_ctx.clear(); }
}
