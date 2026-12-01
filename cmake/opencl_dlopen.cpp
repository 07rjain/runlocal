#define CL_TARGET_OPENCL_VERSION 300
#define CL_USE_DEPRECATED_OPENCL_1_2_APIS
#include <CL/cl.h>
#include <dlfcn.h>
#include <mutex>

// Runtime loader for Android's optional vendor libOpenCL.so.
// Avoids a hard DT_NEEDED dependency so CPU mode always loads cleanly even on devices without OpenCL.

namespace {

void* opencl_handle() {
    static std::once_flag once;
    static void* handle = nullptr;
    std::call_once(once, []() {
        static const char* candidates[] = {
            "libOpenCL.so",
            "/vendor/lib64/libOpenCL.so",
            "/system/vendor/lib64/libOpenCL.so",
            "/vendor/lib64/egl/libGLES_mali.so",
            "/system/lib64/libOpenCL.so"
        };
        for (const char* path : candidates) {
            handle = dlopen(path, RTLD_NOW | RTLD_LOCAL);
            if (handle) break;
        }
    });
    return handle;
}

template <typename Fn>
Fn resolve_cl(const char* name) {
    void* h = opencl_handle();
    return h ? reinterpret_cast<Fn>(dlsym(h, name)) : nullptr;
}

} // namespace

extern "C" {

#define CL_FWD_RET(ret_type, err_val, name, params, args) \
    ret_type CL_API_CALL name params { \
        using Fn = ret_type (CL_API_CALL *) params; \
        static Fn fn = resolve_cl<Fn>(#name); \
        return fn ? fn args : (err_val); \
    }

#define CL_FWD_PTR(ret_type, err_param, name, params, args) \
    ret_type CL_API_CALL name params { \
        using Fn = ret_type (CL_API_CALL *) params; \
        static Fn fn = resolve_cl<Fn>(#name); \
        if (!fn) { if (err_param) *err_param = CL_DEVICE_NOT_FOUND; return nullptr; } \
        return fn args; \
    }

CL_FWD_RET(cl_int, CL_DEVICE_NOT_FOUND, clGetPlatformIDs,
    (cl_uint a, cl_platform_id* b, cl_uint* c), (a, b, c))
CL_FWD_RET(cl_int, CL_DEVICE_NOT_FOUND, clGetPlatformInfo,
    (cl_platform_id a, cl_platform_info b, size_t c, void* d, size_t* e), (a, b, c, d, e))
CL_FWD_RET(cl_int, CL_DEVICE_NOT_FOUND, clGetDeviceIDs,
    (cl_platform_id a, cl_device_type b, cl_uint c, cl_device_id* d, cl_uint* e), (a, b, c, d, e))
CL_FWD_RET(cl_int, CL_DEVICE_NOT_FOUND, clGetDeviceInfo,
    (cl_device_id a, cl_device_info b, size_t c, void* d, size_t* e), (a, b, c, d, e))
CL_FWD_PTR(cl_context, err, clCreateContext,
    (const cl_context_properties* a, cl_uint b, const cl_device_id* c,
     void (CL_CALLBACK* d)(const char*, const void*, size_t, void*), void* e, cl_int* err),
    (a, b, c, d, e, err))
CL_FWD_RET(cl_int, CL_INVALID_CONTEXT, clReleaseContext, (cl_context a), (a))
CL_FWD_PTR(cl_command_queue, err, clCreateCommandQueue,
    (cl_context a, cl_device_id b, cl_command_queue_properties c, cl_int* err), (a, b, c, err))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clReleaseCommandQueue, (cl_command_queue a), (a))
CL_FWD_PTR(cl_mem, err, clCreateBuffer,
    (cl_context a, cl_mem_flags b, size_t c, void* d, cl_int* err), (a, b, c, d, err))
CL_FWD_PTR(cl_mem, err, clCreateBufferWithProperties,
    (cl_context a, const cl_mem_properties* b, cl_mem_flags c, size_t d, void* e, cl_int* err),
    (a, b, c, d, e, err))
CL_FWD_PTR(cl_mem, err, clCreateSubBuffer,
    (cl_mem a, cl_mem_flags b, cl_buffer_create_type c, const void* d, cl_int* err), (a, b, c, d, err))
CL_FWD_PTR(cl_mem, err, clCreateImage,
    (cl_context a, cl_mem_flags b, const cl_image_format* c, const cl_image_desc* d, void* e, cl_int* err),
    (a, b, c, d, e, err))
CL_FWD_RET(cl_int, CL_INVALID_MEM_OBJECT, clReleaseMemObject, (cl_mem a), (a))
CL_FWD_PTR(cl_program, err, clCreateProgramWithSource,
    (cl_context a, cl_uint b, const char** c, const size_t* d, cl_int* err), (a, b, c, d, err))
CL_FWD_PTR(cl_program, err, clCreateProgramWithBinary,
    (cl_context a, cl_uint b, const cl_device_id* c, const size_t* d, const unsigned char** e, cl_int* f, cl_int* err),
    (a, b, c, d, e, f, err))
CL_FWD_RET(cl_int, CL_INVALID_PROGRAM, clReleaseProgram, (cl_program a), (a))
CL_FWD_RET(cl_int, CL_INVALID_PROGRAM, clBuildProgram,
    (cl_program a, cl_uint b, const cl_device_id* c, const char* d,
     void (CL_CALLBACK* e)(cl_program, void*), void* f), (a, b, c, d, e, f))
CL_FWD_RET(cl_int, CL_INVALID_PROGRAM, clGetProgramInfo,
    (cl_program a, cl_program_info b, size_t c, void* d, size_t* e), (a, b, c, d, e))
CL_FWD_RET(cl_int, CL_INVALID_PROGRAM, clGetProgramBuildInfo,
    (cl_program a, cl_device_id b, cl_program_build_info c, size_t d, void* e, size_t* f), (a, b, c, d, e, f))
CL_FWD_PTR(cl_kernel, err, clCreateKernel,
    (cl_program a, const char* b, cl_int* err), (a, b, err))
CL_FWD_RET(cl_int, CL_INVALID_KERNEL, clReleaseKernel, (cl_kernel a), (a))
CL_FWD_RET(cl_int, CL_INVALID_KERNEL, clSetKernelArg,
    (cl_kernel a, cl_uint b, size_t c, const void* d), (a, b, c, d))
CL_FWD_RET(cl_int, CL_INVALID_KERNEL, clGetKernelInfo,
    (cl_kernel a, cl_kernel_info b, size_t c, void* d, size_t* e), (a, b, c, d, e))
CL_FWD_RET(cl_int, CL_INVALID_KERNEL, clGetKernelWorkGroupInfo,
    (cl_kernel a, cl_device_id b, cl_kernel_work_group_info c, size_t d, void* e, size_t* f), (a, b, c, d, e, f))
CL_FWD_RET(cl_int, CL_INVALID_KERNEL, clGetKernelSubGroupInfo,
    (cl_kernel a, cl_device_id b, cl_kernel_sub_group_info c, size_t d, const void* e, size_t f, void* g, size_t* h),
    (a, b, c, d, e, f, g, h))
CL_FWD_RET(cl_int, CL_INVALID_EVENT, clWaitForEvents, (cl_uint a, const cl_event* b), (a, b))
CL_FWD_RET(cl_int, CL_INVALID_EVENT, clReleaseEvent, (cl_event a), (a))
CL_FWD_RET(cl_int, CL_INVALID_EVENT, clGetEventProfilingInfo,
    (cl_event a, cl_profiling_info b, size_t c, void* d, size_t* e), (a, b, c, d, e))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clFlush, (cl_command_queue a), (a))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clFinish, (cl_command_queue a), (a))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clEnqueueReadBuffer,
    (cl_command_queue a, cl_mem b, cl_bool c, size_t d, size_t e, void* f, cl_uint g, const cl_event* h, cl_event* i),
    (a, b, c, d, e, f, g, h, i))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clEnqueueWriteBuffer,
    (cl_command_queue a, cl_mem b, cl_bool c, size_t d, size_t e, const void* f, cl_uint g, const cl_event* h, cl_event* i),
    (a, b, c, d, e, f, g, h, i))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clEnqueueFillBuffer,
    (cl_command_queue a, cl_mem b, const void* c, size_t d, size_t e, size_t f, cl_uint g, const cl_event* h, cl_event* i),
    (a, b, c, d, e, f, g, h, i))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clEnqueueCopyBuffer,
    (cl_command_queue a, cl_mem b, cl_mem c, size_t d, size_t e, size_t f, cl_uint g, const cl_event* h, cl_event* i),
    (a, b, c, d, e, f, g, h, i))
CL_FWD_PTR(void*, err, clEnqueueMapBuffer,
    (cl_command_queue a, cl_mem b, cl_bool c, cl_map_flags d, size_t e, size_t f, cl_uint g, const cl_event* h, cl_event* i, cl_int* err),
    (a, b, c, d, e, f, g, h, i, err))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clEnqueueUnmapMemObject,
    (cl_command_queue a, cl_mem b, void* c, cl_uint d, const cl_event* e, cl_event* f),
    (a, b, c, d, e, f))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clEnqueueNDRangeKernel,
    (cl_command_queue a, cl_kernel b, cl_uint c, const size_t* d, const size_t* e, const size_t* f, cl_uint g, const cl_event* h, cl_event* i),
    (a, b, c, d, e, f, g, h, i))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clEnqueueMarkerWithWaitList,
    (cl_command_queue a, cl_uint b, const cl_event* c, cl_event* d), (a, b, c, d))
CL_FWD_RET(cl_int, CL_INVALID_COMMAND_QUEUE, clEnqueueBarrierWithWaitList,
    (cl_command_queue a, cl_uint b, const cl_event* c, cl_event* d), (a, b, c, d))

} // extern "C"
