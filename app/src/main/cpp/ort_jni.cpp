#include <jni.h>
#include <dlfcn.h>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

#include "ort/onnxruntime_c_api.h"
#include "ort/nnapi_provider_factory.h"
#include "world_engine.h"

namespace {

using GetApiBaseFn = const OrtApiBase* (*)();
using AppendNnapiFn = OrtStatus* (*)(OrtSessionOptions*, uint32_t);

struct OrtRuntime {
    void* lib = nullptr;
    const OrtApi* api = nullptr;
    OrtEnv* env = nullptr;
    OrtMemoryInfo* cpu_mem = nullptr;
    AppendNnapiFn append_nnapi = nullptr;
};

std::mutex g_rt_mutex;
OrtRuntime g_rt;

void check_status(const OrtApi* api, OrtStatus* status, const char* context) {
    if (!status) return;
    std::string msg = api->GetErrorMessage(status);
    api->ReleaseStatus(status);
    throw std::runtime_error(std::string(context) + ": " + msg);
}

OrtRuntime& get_runtime() {
    std::lock_guard<std::mutex> lock(g_rt_mutex);
    if (g_rt.api) return g_rt;
    g_rt.lib = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_GLOBAL);
    if (!g_rt.lib) {
        throw std::runtime_error(std::string("Could not load ONNX Runtime: ") + (dlerror() ? dlerror() : "unknown error"));
    }
    auto get_base = reinterpret_cast<GetApiBaseFn>(dlsym(g_rt.lib, "OrtGetApiBase"));
    if (!get_base) throw std::runtime_error("ONNX Runtime is missing OrtGetApiBase.");
    const OrtApiBase* base = get_base();
    if (!base) throw std::runtime_error("ONNX Runtime returned null API base.");
    // Request API version 20 (compatible with ORT 1.20 through 1.32+).
    g_rt.api = base->GetApi(20);
    if (!g_rt.api) g_rt.api = base->GetApi(17);
    if (!g_rt.api) throw std::runtime_error("Unsupported ONNX Runtime C API version.");
    g_rt.append_nnapi = reinterpret_cast<AppendNnapiFn>(dlsym(g_rt.lib, "OrtSessionOptionsAppendExecutionProvider_Nnapi"));
    check_status(g_rt.api, g_rt.api->CreateEnv(ORT_LOGGING_LEVEL_ERROR, "runlocal", &g_rt.env), "ORT CreateEnv");
    check_status(g_rt.api, g_rt.api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &g_rt.cpu_mem), "ORT CreateCpuMemoryInfo");
    return g_rt;
}

void throw_java(JNIEnv* env, const char* msg) {
    if (!env->ExceptionCheck()) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, msg);
    }
}

std::string jstring_to_utf8(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* p = env->GetStringUTFChars(s, nullptr);
    if (!p) throw std::runtime_error("Could not read JNI string.");
    std::string out(p);
    env->ReleaseStringUTFChars(s, p);
    return out;
}

struct SessionHolder {
    const OrtApi* api = nullptr;
    OrtSession* session = nullptr;
    std::vector<std::string> output_names;
    ~SessionHolder() {
        if (session && api) api->ReleaseSession(session);
    }
};

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_app_pocket_local_LocalOrtNative_open(JNIEnv* env, jobject, jstring modelPath, jint threads, jboolean useGpu) {
    try {
        auto& rt = get_runtime();
        const auto* api = rt.api;
        const std::string path = jstring_to_utf8(env, modelPath);

        OrtSessionOptions* opts = nullptr;
        check_status(api, api->CreateSessionOptions(&opts), "ORT CreateSessionOptions");
        auto opts_guard = std::unique_ptr<OrtSessionOptions, void(*)(OrtSessionOptions*)>(
            opts, [](OrtSessionOptions* p) { get_runtime().api->ReleaseSessionOptions(p); });

        const int clamped = threads < 1 ? 2 : (threads > 8 ? 8 : threads);
        check_status(api, api->SetIntraOpNumThreads(opts, clamped), "ORT SetIntraOpNumThreads");
        check_status(api, api->SetInterOpNumThreads(opts, 1), "ORT SetInterOpNumThreads");
        check_status(api, api->SetSessionGraphOptimizationLevel(opts, ORT_ENABLE_ALL), "ORT OptLevel");
        check_status(api, api->EnableMemPattern(opts), "ORT MemPattern");

        if (useGpu) {
            if (!rt.append_nnapi) {
                throw std::runtime_error("GPU/NNAPI acceleration is unavailable in this ONNX Runtime build. Choose CPU only and retry.");
            }
            // Disable NNAPI CPU reference fallback so GPU requests never silently fall back to CPU.
            OrtStatus* status = rt.append_nnapi(opts, NNAPI_FLAG_USE_FP16 | NNAPI_FLAG_CPU_DISABLED);
            if (status) {
                std::string msg = api->GetErrorMessage(status);
                api->ReleaseStatus(status);
                throw std::runtime_error("GPU/NNAPI acceleration could not initialize (" + msg + "). Choose CPU only and retry.");
            }
        }

        auto holder = std::make_unique<SessionHolder>();
        holder->api = api;
        check_status(api, api->CreateSession(rt.env, path.c_str(), opts, &holder->session), "ORT CreateSession");
        OrtAllocator* allocator = nullptr;
        check_status(api, api->GetAllocatorWithDefaultOptions(&allocator), "ORT GetAllocator");
        size_t out_count = 0;
        check_status(api, api->SessionGetOutputCount(holder->session, &out_count), "ORT SessionGetOutputCount");
        holder->output_names.reserve(out_count);
        for (size_t i = 0; i < out_count; ++i) {
            char* name = nullptr;
            check_status(api, api->SessionGetOutputName(holder->session, i, allocator, &name), "ORT SessionGetOutputName");
            holder->output_names.emplace_back(name);
            check_status(api, api->AllocatorFree(allocator, name), "ORT AllocatorFree");
        }
        return reinterpret_cast<jlong>(holder.release());
    } catch (const std::exception& e) {
        throw_java(env, e.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_pocket_local_LocalOrtNative_close(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<SessionHolder*>(handle);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_app_pocket_local_LocalOrtNative_run(
    JNIEnv* env, jobject, jlong handle,
    jobjectArray inputNames,
    jobjectArray inputData,
    jobjectArray inputShapes,
    jbooleanArray inputIsLong,
    jobjectArray outputNames
) {
    try {
        if (handle == 0) throw std::runtime_error("ONNX session is closed.");
        auto& rt = get_runtime();
        const auto* api = rt.api;
        auto* holder = reinterpret_cast<SessionHolder*>(handle);

        const jsize n_in = env->GetArrayLength(inputNames);
        const jsize n_out = outputNames ? env->GetArrayLength(outputNames) : static_cast<jsize>(holder->output_names.size());
        std::vector<std::string> in_name_strs(n_in);
        std::vector<const char*> in_name_ptrs(n_in);
        std::vector<std::string> out_name_strs(n_out);
        std::vector<const char*> out_name_ptrs(n_out);

        std::vector<jboolean> is_long_vec(n_in);
        env->GetBooleanArrayRegion(inputIsLong, 0, n_in, is_long_vec.data());

        // Pin backing data buffers for the duration of api->Run().
        std::vector<std::vector<float>> float_bufs(n_in);
        std::vector<std::vector<int64_t>> long_bufs(n_in);
        std::vector<std::vector<int64_t>> shape_bufs(n_in);
        std::vector<OrtValue*> in_values(n_in, nullptr);
        std::vector<OrtValue*> out_values(n_out, nullptr);

        auto release_values = [&]() {
            for (auto* v : in_values) if (v) api->ReleaseValue(v);
            for (auto* v : out_values) if (v) api->ReleaseValue(v);
        };

        try {
            for (jsize i = 0; i < n_in; ++i) {
                auto jname = static_cast<jstring>(env->GetObjectArrayElement(inputNames, i));
                in_name_strs[i] = jstring_to_utf8(env, jname);
                env->DeleteLocalRef(jname);
                in_name_ptrs[i] = in_name_strs[i].c_str();

                auto jshape = static_cast<jlongArray>(env->GetObjectArrayElement(inputShapes, i));
                const jsize rank = env->GetArrayLength(jshape);
                shape_bufs[i].resize(rank);
                env->GetLongArrayRegion(jshape, 0, rank, reinterpret_cast<jlong*>(shape_bufs[i].data()));
                env->DeleteLocalRef(jshape);

                jobject jdata = env->GetObjectArrayElement(inputData, i);
                if (is_long_vec[i]) {
                    auto arr = static_cast<jlongArray>(jdata);
                    const jsize len = env->GetArrayLength(arr);
                    long_bufs[i].resize(len);
                    env->GetLongArrayRegion(arr, 0, len, reinterpret_cast<jlong*>(long_bufs[i].data()));
                    env->DeleteLocalRef(jdata);
                    check_status(api, api->CreateTensorWithDataAsOrtValue(
                        rt.cpu_mem, long_bufs[i].data(), long_bufs[i].size() * sizeof(int64_t),
                        shape_bufs[i].data(), shape_bufs[i].size(), ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &in_values[i]),
                        "ORT CreateInt64Tensor");
                } else {
                    auto arr = static_cast<jfloatArray>(jdata);
                    const jsize len = env->GetArrayLength(arr);
                    float_bufs[i].resize(len);
                    env->GetFloatArrayRegion(arr, 0, len, float_bufs[i].data());
                    env->DeleteLocalRef(jdata);
                    check_status(api, api->CreateTensorWithDataAsOrtValue(
                        rt.cpu_mem, float_bufs[i].data(), float_bufs[i].size() * sizeof(float),
                        shape_bufs[i].data(), shape_bufs[i].size(), ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &in_values[i]),
                        "ORT CreateFloatTensor");
                }
            }

            for (jsize i = 0; i < n_out; ++i) {
                if (outputNames) {
                    auto jname = static_cast<jstring>(env->GetObjectArrayElement(outputNames, i));
                    out_name_strs[i] = jstring_to_utf8(env, jname);
                    env->DeleteLocalRef(jname);
                    out_name_ptrs[i] = out_name_strs[i].c_str();
                } else {
                    out_name_ptrs[i] = holder->output_names[i].c_str();
                }
            }

            check_status(api, api->Run(holder->session, nullptr,
                in_name_ptrs.data(), in_values.data(), static_cast<size_t>(n_in),
                out_name_ptrs.data(), static_cast<size_t>(n_out), out_values.data()), "ORT Run");

            jclass tensor_cls = env->FindClass("app/pocket/local/LocalOrtTensor");
            if (!tensor_cls) throw std::runtime_error("Missing LocalOrtTensor class.");
            jmethodID ctor = env->GetMethodID(tensor_cls, "<init>", "([J[F[J)V");
            if (!ctor) throw std::runtime_error("Missing LocalOrtTensor constructor.");

            jobjectArray results = env->NewObjectArray(n_out, tensor_cls, nullptr);
            for (jsize i = 0; i < n_out; ++i) {
                OrtTensorTypeAndShapeInfo* info = nullptr;
                check_status(api, api->GetTensorTypeAndShape(out_values[i], &info), "ORT GetTensorTypeAndShape");
                auto info_guard = std::unique_ptr<OrtTensorTypeAndShapeInfo, void(*)(OrtTensorTypeAndShapeInfo*)>(
                    info, [](OrtTensorTypeAndShapeInfo* p) { get_runtime().api->ReleaseTensorTypeAndShapeInfo(p); });

                ONNXTensorElementDataType elem_type = ONNX_TENSOR_ELEMENT_DATA_TYPE_UNDEFINED;
                check_status(api, api->GetTensorElementType(info, &elem_type), "ORT GetTensorElementType");
                size_t dims_count = 0;
                check_status(api, api->GetDimensionsCount(info, &dims_count), "ORT GetDimensionsCount");
                std::vector<int64_t> dims(dims_count);
                if (dims_count > 0) check_status(api, api->GetDimensions(info, dims.data(), dims_count), "ORT GetDimensions");
                size_t elem_count = 0;
                check_status(api, api->GetTensorShapeElementCount(info, &elem_count), "ORT GetTensorShapeElementCount");
                if (elem_count == 0 || elem_count > 8000000) throw std::runtime_error("ONNX output tensor size out of bounds.");

                jlongArray jshape = env->NewLongArray(static_cast<jsize>(dims_count));
                if (dims_count > 0) env->SetLongArrayRegion(jshape, 0, static_cast<jsize>(dims_count), reinterpret_cast<const jlong*>(dims.data()));

                jfloatArray jfloats = nullptr;
                jlongArray jlongs = nullptr;
                void* raw = nullptr;
                check_status(api, api->GetTensorMutableData(out_values[i], &raw), "ORT GetTensorMutableData");
                if (elem_type == ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT) {
                    jfloats = env->NewFloatArray(static_cast<jsize>(elem_count));
                    env->SetFloatArrayRegion(jfloats, 0, static_cast<jsize>(elem_count), static_cast<const float*>(raw));
                } else if (elem_type == ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64) {
                    jlongs = env->NewLongArray(static_cast<jsize>(elem_count));
                    env->SetLongArrayRegion(jlongs, 0, static_cast<jsize>(elem_count), static_cast<const jlong*>(raw));
                } else {
                    throw std::runtime_error("Unsupported ONNX output tensor data type.");
                }

                jobject item = env->NewObject(tensor_cls, ctor, jshape, jfloats, jlongs);
                env->SetObjectArrayElement(results, i, item);
                env->DeleteLocalRef(jshape);
                if (jfloats) env->DeleteLocalRef(jfloats);
                if (jlongs) env->DeleteLocalRef(jlongs);
                env->DeleteLocalRef(item);
            }
            release_values();
            return results;
        } catch (...) {
            release_values();
            throw;
        }
    } catch (const std::exception& e) {
        throw_java(env, e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_app_pocket_local_WorldNative_open(
    JNIEnv* env, jobject, jstring modelPath, jint threads, jboolean useGpu
) {
    try {
        auto& rt = get_runtime();
        const std::string path = jstring_to_utf8(env, modelPath);
        auto session = std::make_unique<runlocal::TinyRealmSession>(
            rt.api, rt.env, rt.cpu_mem, rt.append_nnapi, path, threads, useGpu == JNI_TRUE);
        return reinterpret_cast<jlong>(session.release());
    } catch (const std::exception& e) {
        throw_java(env, e.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_pocket_local_WorldNative_loadSeed(JNIEnv* env, jobject, jlong handle, jstring seedPath) {
    try {
        if (handle == 0) throw std::runtime_error("World model session is closed.");
        auto* session = reinterpret_cast<runlocal::TinyRealmSession*>(handle);
        session->load_seed(jstring_to_utf8(env, seedPath));
    } catch (const std::exception& e) {
        throw_java(env, e.what());
    }
}

extern "C" JNIEXPORT jfloat JNICALL
Java_app_pocket_local_WorldNative_step(
    JNIEnv* env, jobject, jlong handle,
    jfloat steer, jfloat pitch, jfloat throttle, jfloat boost, jfloat strafe,
    jintArray argbOut
) {
    try {
        if (handle == 0) throw std::runtime_error("World model session is closed.");
        if (!argbOut || env->GetArrayLength(argbOut) != static_cast<jsize>(runlocal::TinyRealmSession::kPixels)) {
            throw std::runtime_error("World output pixel buffer must have 256 x 256 elements.");
        }
        auto* session = reinterpret_cast<runlocal::TinyRealmSession*>(handle);
        std::vector<uint32_t> pixels(runlocal::TinyRealmSession::kPixels);
        const float ms = session->step(steer, pitch, throttle, boost, strafe, pixels.data());
        env->SetIntArrayRegion(
            argbOut, 0, static_cast<jsize>(runlocal::TinyRealmSession::kPixels),
            reinterpret_cast<const jint*>(pixels.data()));
        return ms;
    } catch (const std::exception& e) {
        throw_java(env, e.what());
        return -1.0f;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_pocket_local_WorldNative_close(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<runlocal::TinyRealmSession*>(handle);
}
