#include "vk_context.hpp"

#include <dlfcn.h>

#include <atomic>
#include <chrono>
#include <cstdlib>
#include <cstring>

#include "../../core/logger.hpp"

#define MLR_VK_DEFINE_PFN(name) __attribute__((visibility("hidden"))) PFN_##name name = nullptr;
MLR_VK_FUNCTIONS(MLR_VK_DEFINE_PFN)
MLR_VK_RT_FUNCTIONS(MLR_VK_DEFINE_PFN)
#undef MLR_VK_DEFINE_PFN

namespace machlator::gfx::vk {
namespace {
constexpr const char* kTag = "MLR_VK";

#define MLR_VK_COUNT(name) +1u
constexpr unsigned kDeviceFunctionCount = 0u MLR_VK_DEVICE_FUNCTIONS(MLR_VK_COUNT);
#undef MLR_VK_COUNT

// set_device_dispatch(); atomic only because the setter may run on another thread than VkContext::init.
std::atomic<bool> g_device_dispatch{true};

// File name of the library `fn` lies in ("?" when unknown): shows in the log whether vkCmdDraw goes to the loader
// (libvulkan.so) or straight to the driver (vulkan.adreno.so, a custom HAL).
const char* library_of(const void* fn) {
    Dl_info info{};
    if (!fn || !dladdr(fn, &info) || !info.dli_fname) return "?";
    const char* slash = std::strrchr(info.dli_fname, '/');
    return slash ? slash + 1 : info.dli_fname;
}

// Core names promoted from KHR extensions in Vulkan 1.2. Drivers that report a 1.1 physical device (Adreno on
// Android 14) expose only the KHR spelling through vkGetDeviceProcAddr: the loader's core trampoline then jumps to
// a null dispatch slot. Resolve the KHR entry point instead and call it directly.
const char* promoted_alias(const char* name) {
    if (std::strcmp(name, "vkGetBufferDeviceAddress") == 0) return "vkGetBufferDeviceAddressKHR";
    if (std::strcmp(name, "vkCmdDrawIndirectCount") == 0) return "vkCmdDrawIndirectCountKHR";
    if (std::strcmp(name, "vkCmdDrawIndexedIndirectCount") == 0) return "vkCmdDrawIndexedIndirectCountKHR";
    return nullptr;
}

// pipeline_destroys()
std::atomic<uint64_t> g_pipes_destroyed{0};
std::atomic<int64_t> g_pipe_destroyed_ns{0};
bool g_keep_pipelines = false;                        // set before any other thread has the device
PFN_vkDestroyPipeline g_destroy_pipeline = nullptr;  // the driver's

VKAPI_ATTR void VKAPI_CALL counted_destroy_pipeline(VkDevice device, VkPipeline pipeline, const VkAllocationCallbacks* alloc) {
    if (pipeline == VK_NULL_HANDLE) return;
    g_pipes_destroyed.fetch_add(1, std::memory_order_relaxed);
    g_pipe_destroyed_ns.store(std::chrono::steady_clock::now().time_since_epoch() / std::chrono::nanoseconds(1),
                              std::memory_order_relaxed);
    if (!g_keep_pipelines) g_destroy_pipeline(device, pipeline, alloc);
}

void count_pipeline_destroys() {
    if (!vkDestroyPipeline || vkDestroyPipeline == &counted_destroy_pipeline) return;
    const char* v = std::getenv("MACHLATOR_KEEP_PIPELINES");
    g_keep_pipelines = v && std::strcmp(v, "1") == 0;
    g_destroy_pipeline = vkDestroyPipeline;
    vkDestroyPipeline = &counted_destroy_pipeline;
    if (g_keep_pipelines) MLR_LOGW(kTag, "Pipelines are never destroyed in this run (MACHLATOR_KEEP_PIPELINES=1, a test)");
}
}  // namespace

PipelineDestroys pipeline_destroys() {
    return {g_pipes_destroyed.load(std::memory_order_relaxed), g_pipe_destroyed_ns.load(std::memory_order_relaxed),
            g_keep_pipelines};
}

void set_device_dispatch(bool device_table) {
    g_device_dispatch.store(device_table, std::memory_order_relaxed);
}

void load_vulkan_device_functions(VkDevice device) {
    if (!g_device_dispatch.load(std::memory_order_relaxed)) {
        MLR_LOGI(kTag, "Vulkan dispatch: loader trampolines (device table off by setting): 0 of %u device-level entry "
                 "points re-resolved; vkCmdDraw in %s", kDeviceFunctionCount,
                 library_of(reinterpret_cast<const void*>(vkCmdDraw)));
        count_pipeline_destroys();
        return;
    }
    if (device == VK_NULL_HANDLE || !vkGetDeviceProcAddr) {
        MLR_LOGE(kTag, "Vulkan dispatch: no device / vkGetDeviceProcAddr, staying on the loader trampolines");
        return;
    }
    // Runs on the thread that creates the device, before the Metal runtime, the game's threads and the frame
    // generation libraries exist (game_runner: VkContext::init precedes register_metal_framework). So nothing reads
    // these pointers while they change, and wrappers installed later (the call-accounting thunks of
    // install_vk_call_accounting) wrap the device's addresses instead of being overwritten by them. LSFG
    // resolves its own tables from vkGetInstanceProcAddr and never see these pointers.
    unsigned resolved = 0, moved = 0, kept = 0;
#define MLR_VK_DEVICE(name)                                                                                    \
    {                                                                                                          \
        auto fn = reinterpret_cast<PFN_##name>(vkGetDeviceProcAddr(device, #name));                            \
        const char* via = #name;                                                                               \
        if (!fn) {                                                                                             \
            if (const char* alias = promoted_alias(#name)) {                                                   \
                fn = reinterpret_cast<PFN_##name>(vkGetDeviceProcAddr(device, alias));                         \
                if (fn) via = alias;                                                                           \
            }                                                                                                  \
        }                                                                                                      \
        if (fn) {                                                                                              \
            if (fn != name) ++moved;                                                                           \
            name = fn;                                                                                         \
            ++resolved;                                                                                        \
            if (std::strcmp(via, #name) != 0) {                                                                \
                MLR_LOGI(kTag, "Vulkan dispatch: %s = NULL, resolved as %s (%p)", #name, via,                  \
                         reinterpret_cast<const void*>(fn));                                                   \
            }                                                                                                  \
        } else {                                                                                               \
            ++kept;                                                                                            \
            MLR_LOGW(kTag, "Vulkan dispatch: vkGetDeviceProcAddr(%s) = NULL, keeping the loader's %p", #name,  \
                     reinterpret_cast<const void*>(name));                                                     \
        }                                                                                                      \
    }
    MLR_VK_DEVICE_FUNCTIONS(MLR_VK_DEVICE)
#undef MLR_VK_DEVICE
    MLR_LOGI(kTag, "Vulkan dispatch: device table (vkGetDeviceProcAddr): %u of %u device-level entry points "
             "re-resolved (%u at a new address), %u kept on the loader; vkCmdDraw in %s",
             resolved, kDeviceFunctionCount, moved, kept, library_of(reinterpret_cast<const void*>(vkCmdDraw)));
    count_pipeline_destroys();
}

void* open_system_vulkan_loader() {
#ifdef __ANDROID__
    constexpr const char* kLoader = "libvulkan.so";
#else
    // glibc systems ship the Khronos loader under its soname only; libvulkan.so is the -dev package's link.
    constexpr const char* kLoader = "libvulkan.so.1";
#endif
    void* h = dlopen(kLoader, RTLD_NOW | RTLD_LOCAL);
    if (!h) {
        const char* err = dlerror();
        MLR_LOGE(kTag, "dlopen(%s) failed: %s", kLoader, err ? err : "?");
    }
    return h;
}

void reset_vulkan_functions() {
#define MLR_VK_RESET(name) name = nullptr;
    MLR_VK_FUNCTIONS(MLR_VK_RESET)
    MLR_VK_RT_FUNCTIONS(MLR_VK_RESET)
#undef MLR_VK_RESET
}

bool load_vulkan_ray_tracing_functions(VkDevice device) {
    unsigned unresolved = 0;
#define MLR_VK_DEVICE(name)                                                                       \
    name = reinterpret_cast<PFN_##name>(vkGetDeviceProcAddr(device, #name));                      \
    if (!name) {                                                                                  \
        ++unresolved;                                                                             \
        MLR_LOGE(kTag, "Ray tracing entry point %s is not provided by the driver", #name);        \
    }
    MLR_VK_RT_FUNCTIONS(MLR_VK_DEVICE)
#undef MLR_VK_DEVICE
    return unresolved == 0;
}

bool load_vulkan_global_functions(void* loader, const char* label) {
    reset_vulkan_functions();
    if (!loader) return false;
    unsigned found = 0, missing = 0;
#define MLR_VK_DLSYM(name)                                                   \
    name = reinterpret_cast<PFN_##name>(dlsym(loader, #name));               \
    if (name) ++found; else ++missing;
    MLR_VK_FUNCTIONS(MLR_VK_DLSYM)
#undef MLR_VK_DLSYM
    MLR_LOGI(kTag, "Vulkan loader [%s]: %u entry points exported, %u left for vkGetInstanceProcAddr",
             label ? label : "?", found, missing);
    if (!vkGetInstanceProcAddr || !vkCreateInstance) {
        MLR_LOGE(kTag, "Vulkan loader [%s] lacks vkGetInstanceProcAddr/vkCreateInstance", label ? label : "?");
        return false;
    }
    return true;
}

void load_vulkan_instance_functions(VkInstance instance) {
    unsigned unresolved = 0;
#define MLR_VK_INSTANCE(name)                                                                     \
    if (!name) {                                                                                  \
        name = reinterpret_cast<PFN_##name>(vkGetInstanceProcAddr(instance, #name));              \
        if (name) {                                                                               \
            MLR_LOGI(kTag, "Vulkan entry point %s resolved via vkGetInstanceProcAddr", #name);    \
        } else {                                                                                  \
            ++unresolved;                                                                         \
            MLR_LOGE(kTag, "Vulkan entry point %s is not provided by the loader/driver", #name);  \
        }                                                                                         \
    }
    MLR_VK_FUNCTIONS(MLR_VK_INSTANCE)
#undef MLR_VK_INSTANCE
    if (unresolved) MLR_LOGE(kTag, "%u Vulkan entry points unresolved", unresolved);
}

}  // namespace machlator::gfx::vk
