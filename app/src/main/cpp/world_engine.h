#pragma once

#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <memory>
#include <mutex>
#include <random>
#include <stdexcept>
#include <string>
#include <vector>

#include "ort/onnxruntime_c_api.h"
#include "ort/nnapi_provider_factory.h"

namespace runlocal {

// IEEE-754 binary32 -> binary16 (hardware fcvtn on ARM64 when available, exact round-to-nearest-even fallback).
inline uint16_t float_to_f16(float value) {
#if defined(__aarch64__) && defined(__ARM_FP16_FORMAT_IEEE)
    __fp16 h = static_cast<__fp16>(value);
    uint16_t out = 0;
    std::memcpy(&out, &h, sizeof(out));
    return out;
#else
    uint32_t bits = 0;
    std::memcpy(&bits, &value, sizeof(bits));
    const uint32_t sign = (bits >> 16) & 0x8000u;
    const uint32_t raw_exp = (bits >> 23) & 0xFFu;
    uint32_t mant = bits & 0x007FFFFFu;

    if (raw_exp == 0xFFu) {
        if (mant != 0) return static_cast<uint16_t>(sign | 0x7E00u | (mant >> 13));
        return static_cast<uint16_t>(sign | 0x7C00u);
    }

    int32_t exp = static_cast<int32_t>(raw_exp) - 127 + 15;
    if (exp <= 0) {
        if (exp < -10) return static_cast<uint16_t>(sign);
        mant |= 0x00800000u;
        const uint32_t shift = static_cast<uint32_t>(14 - exp);
        uint32_t half_mant = mant >> shift;
        const uint32_t round_bit = (mant >> (shift - 1)) & 1u;
        const uint32_t sticky = (mant & ((1u << (shift - 1)) - 1u)) != 0 ? 1u : 0u;
        if (round_bit && (sticky || (half_mant & 1u))) half_mant += 1u;
        return static_cast<uint16_t>(sign | half_mant);
    }

    if (exp >= 31) {
        return static_cast<uint16_t>(sign | 0x7C00u);
    }

    uint32_t half_mant = mant >> 13;
    const uint32_t round_bit = (mant >> 12) & 1u;
    const uint32_t sticky = (mant & 0xFFFu) != 0 ? 1u : 0u;
    if (round_bit && (sticky || (half_mant & 1u))) {
        half_mant += 1u;
        if (half_mant == 0x0400u) {
            half_mant = 0;
            exp += 1;
            if (exp >= 31) return static_cast<uint16_t>(sign | 0x7C00u);
        }
    }
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | half_mant);
#endif
}

// IEEE-754 binary16 -> binary32.
inline float f16_to_float(uint16_t h) {
    const uint32_t sign = static_cast<uint32_t>(h & 0x8000u) << 16;
    uint32_t exp = (h >> 10) & 0x1Fu;
    uint32_t mant = h & 0x03FFu;
    uint32_t bits = 0;
    if (exp == 0) {
        if (mant == 0) {
            bits = sign;
        } else {
            exp = 1;
            while ((mant & 0x0400u) == 0) {
                mant <<= 1;
                exp--;
            }
            mant &= 0x03FFu;
            bits = sign | ((exp + 127 - 15) << 23) | (mant << 13);
        }
    } else if (exp == 31) {
        bits = sign | 0x7F800000u | (mant << 13);
    } else {
        bits = sign | ((exp + 127 - 15) << 23) | (mant << 13);
    }
    float out = 0.0f;
    std::memcpy(&out, &bits, sizeof(out));
    return out;
}

// Precomputed 64 KB LUT for branchless FP16 -> [0, 255] pixel conversion.
inline const std::array<uint8_t, 65536>& f16_to_u8_lut() {
    static std::array<uint8_t, 65536> lut;
    static std::once_flag once;
    std::call_once(once, []() {
        for (uint32_t i = 0; i < 65536; ++i) {
            const float v = f16_to_float(static_cast<uint16_t>(i));
            if (!std::isfinite(v) || v <= 0.0f) {
                lut[i] = 0;
            } else if (v >= 255.0f) {
                lut[i] = 255;
            } else {
                lut[i] = static_cast<uint8_t>(v + 0.5f);
            }
        }
    });
    return lut;
}

inline uint8_t f16_to_u8(uint16_t h) {
    return f16_to_u8_lut()[h];
}

// Compact, fast xoshiro128++ PRNG (16-byte state vs 2.5 KB for mt19937).
struct FastRng {
    uint32_t s[4] = {0x9E3779B9u, 0x243F6A88u, 0xB7E15162u, 0xDEADCAFEu};

    void seed(uint32_t value) {
        uint64_t x = static_cast<uint64_t>(value) + 0x9E3779B97F4A7C15ULL;
        for (int i = 0; i < 4; ++i) {
            x += 0x9E3779B97F4A7C15ULL;
            uint64_t z = x;
            z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ULL;
            z = (z ^ (z >> 27)) * 0x94D049BB133111EBULL;
            s[i] = static_cast<uint32_t>((z ^ (z >> 31)) & 0xFFFFFFFFu);
        }
        if ((s[0] | s[1] | s[2] | s[3]) == 0) s[0] = 1u;
    }

    static inline uint32_t rotl(uint32_t x, int k) {
        return (x << k) | (x >> (32 - k));
    }

    inline uint32_t next() {
        const uint32_t result = rotl(s[0] + s[3], 7) + s[0];
        const uint32_t t = s[1] << 9;
        s[2] ^= s[0];
        s[3] ^= s[1];
        s[1] ^= s[2];
        s[0] ^= s[3];
        s[2] ^= t;
        s[3] = rotl(s[3], 11);
        return result;
    }
};

// TinyRealm-45M native ONNX Runtime session with zero-copy ping-pong FP16 KV caches.
class TinyRealmSession {
public:
    using AppendNnapiFn = OrtStatus* (*)(OrtSessionOptions*, uint32_t);

    static constexpr int64_t kFrameSize = 256;
    static constexpr size_t kPixels = static_cast<size_t>(kFrameSize * kFrameSize);
    static constexpr size_t kNoiseElems = 1 * 32 * 16 * 16;
    static constexpr size_t kActionElems = 1 * 5;
    static constexpr size_t kKvElems = 12 * 1 * 8 * 1040 * 64;
    static constexpr size_t kKvBytes = kKvElems * sizeof(uint16_t);
    static constexpr size_t kSeedBytes = kKvBytes * 2;
    static constexpr size_t kRgbElems = 1 * 3 * kPixels;

    TinyRealmSession(
        const OrtApi* api,
        OrtEnv* env,
        OrtMemoryInfo* cpu_mem,
        AppendNnapiFn append_nnapi,
        const std::string& model_path,
        int threads,
        bool use_gpu
    ) : api_(api),
        noise_buf_(kNoiseElems),
        action_buf_(kActionElems),
        rgb_buf_(kRgbElems),
        argb_buf_(kPixels),
        k_buf_{std::vector<uint16_t>(kKvElems), std::vector<uint16_t>(kKvElems)},
        v_buf_{std::vector<uint16_t>(kKvElems), std::vector<uint16_t>(kKvElems)} {
        rng_.seed(0x5EED1234u);
        OrtSessionOptions* opts = nullptr;
        check(api_->CreateSessionOptions(&opts), "ORT CreateSessionOptions");
        struct OptsReleaser {
            const OrtApi* api;
            OrtSessionOptions* p;
            ~OptsReleaser() { if (p && api) api->ReleaseSessionOptions(p); }
        } releaser{api_, opts};

        const int clamped = threads < 1 ? 2 : (threads > 8 ? 8 : threads);
        check(api_->SetIntraOpNumThreads(opts, clamped), "ORT SetIntraOpNumThreads");
        check(api_->SetInterOpNumThreads(opts, 1), "ORT SetInterOpNumThreads");
        check(api_->SetSessionExecutionMode(opts, ORT_SEQUENTIAL), "ORT ExecutionMode");
        check(api_->SetSessionGraphOptimizationLevel(opts, ORT_ENABLE_ALL), "ORT OptLevel");
        check(api_->EnableMemPattern(opts), "ORT MemPattern");
        // Keep intra-op worker threads hot between consecutive world frames for steadier frame pacing.
        if (api_->AddSessionConfigEntry) {
            OrtStatus* cfg = api_->AddSessionConfigEntry(opts, "session.intra_op.allow_spinning", "1");
            if (cfg) api_->ReleaseStatus(cfg);
        }

        if (use_gpu) {
            if (!append_nnapi) {
                throw std::runtime_error("GPU/NNAPI acceleration is unavailable in this ONNX Runtime build. Choose CPU only and retry.");
            }
            // Never allow silent CPU fallback when the user explicitly requests GPU.
            OrtStatus* status = append_nnapi(opts, NNAPI_FLAG_USE_FP16 | NNAPI_FLAG_CPU_DISABLED);
            if (status) {
                std::string msg = api_->GetErrorMessage(status);
                api_->ReleaseStatus(status);
                throw std::runtime_error("GPU/NNAPI acceleration could not initialize (" + msg + "). Choose CPU only and retry.");
            }
        }

        check(api_->CreateSession(env, model_path.c_str(), opts, &session_), "ORT CreateSession");

        static constexpr int64_t kNoiseShape[4] = {1, 32, 16, 16};
        static constexpr int64_t kActionShape[2] = {1, 5};
        static constexpr int64_t kKvShape[5] = {12, 1, 8, 1040, 64};
        static constexpr int64_t kRgbShape[4] = {1, 3, kFrameSize, kFrameSize};

        try {
            check(api_->CreateTensorWithDataAsOrtValue(
                cpu_mem, noise_buf_.data(), noise_buf_.size() * sizeof(uint16_t),
                kNoiseShape, 4, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16, &noise_val_), "ORT noise tensor");
            check(api_->CreateTensorWithDataAsOrtValue(
                cpu_mem, action_buf_.data(), action_buf_.size() * sizeof(uint16_t),
                kActionShape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16, &action_val_), "ORT action tensor");
            check(api_->CreateTensorWithDataAsOrtValue(
                cpu_mem, rgb_buf_.data(), rgb_buf_.size() * sizeof(uint16_t),
                kRgbShape, 4, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16, &rgb_val_), "ORT rgb tensor");
            for (int i = 0; i < 2; ++i) {
                check(api_->CreateTensorWithDataAsOrtValue(
                    cpu_mem, k_buf_[i].data(), k_buf_[i].size() * sizeof(uint16_t),
                    kKvShape, 5, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16, &k_val_[i]), "ORT k_cache tensor");
                check(api_->CreateTensorWithDataAsOrtValue(
                    cpu_mem, v_buf_[i].data(), v_buf_[i].size() * sizeof(uint16_t),
                    kKvShape, 5, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16, &v_val_[i]), "ORT v_cache tensor");
            }
        } catch (...) {
            release_resources();
            throw;
        }
        (void)f16_to_u8_lut();
    }

    ~TinyRealmSession() {
        release_resources();
    }

    TinyRealmSession(const TinyRealmSession&) = delete;
    TinyRealmSession& operator=(const TinyRealmSession&) = delete;

    uint32_t* scratch_argb() { return argb_buf_.data(); }

    void load_seed(const std::string& seed_path, uint32_t rng_seed = 0) {
        std::ifstream in(seed_path, std::ios::binary | std::ios::ate);
        if (!in) throw std::runtime_error("Could not open world seed file: " + seed_path);
        const std::streamoff size = in.tellg();
        if (size != static_cast<std::streamoff>(kSeedBytes)) {
            throw std::runtime_error("World seed file size mismatch (expected " +
                std::to_string(kSeedBytes) + " bytes, got " + std::to_string(size) + ").");
        }
        in.seekg(0, std::ios::beg);
        if (!in.read(reinterpret_cast<char*>(k_buf_[0].data()), static_cast<std::streamsize>(kKvBytes))) {
            throw std::runtime_error("Could not read world seed K cache.");
        }
        if (!in.read(reinterpret_cast<char*>(v_buf_[0].data()), static_cast<std::streamsize>(kKvBytes))) {
            throw std::runtime_error("Could not read world seed V cache.");
        }
        cur_ = 0;
        seed_loaded_ = true;
        if (rng_seed == 0) {
            std::random_device rd;
            rng_.seed(rd());
        } else {
            rng_.seed(rng_seed);
        }
    }

    // Runs one frame with freshly sampled Gaussian noise. Returns exact inference time in ms.
    float step(float steer, float pitch, float throttle, float boost, float strafe, uint32_t* argb_out) {
        fill_normal_noise();
        return step_with_current_noise(steer, pitch, throttle, boost, strafe, argb_out);
    }

    // Deterministic entry point for testing against an external noise tensor.
    float step_with_noise(
        const uint16_t* noise_f16,
        float steer, float pitch, float throttle, float boost, float strafe,
        uint32_t* argb_out
    ) {
        std::memcpy(noise_buf_.data(), noise_f16, kNoiseElems * sizeof(uint16_t));
        return step_with_current_noise(steer, pitch, throttle, boost, strafe, argb_out);
    }

private:
    static float clamp_f(float v, float lo, float hi) {
        if (!std::isfinite(v)) return lo;
        return v < lo ? lo : (v > hi ? hi : v);
    }

    void check(OrtStatus* status, const char* context) const {
        if (!status) return;
        std::string msg = api_->GetErrorMessage(status);
        api_->ReleaseStatus(status);
        throw std::runtime_error(std::string(context) + ": " + msg);
    }

    void fill_normal_noise() {
        constexpr float kTwoPi = 6.28318530717958647692f;
        constexpr float kInv2p32 = 2.3283064365386963e-10f;
        uint16_t* dst = noise_buf_.data();
        for (size_t i = 0; i < kNoiseElems; i += 2) {
            const float u1 = (static_cast<float>(rng_.next()) + 0.5f) * kInv2p32;
            const float u2 = static_cast<float>(rng_.next()) * kInv2p32;
            const float r = std::sqrt(-2.0f * std::log(u1));
            const float theta = kTwoPi * u2;
            dst[i] = float_to_f16(r * std::cos(theta));
            dst[i + 1] = float_to_f16(r * std::sin(theta));
        }
    }

    float step_with_current_noise(
        float steer, float pitch, float throttle, float boost, float strafe,
        uint32_t* argb_out
    ) {
        if (!seed_loaded_) throw std::runtime_error("Load a world seed before stepping.");
        action_buf_[0] = float_to_f16(clamp_f(steer, -1.0f, 1.0f));
        action_buf_[1] = float_to_f16(clamp_f(pitch, -1.0f, 1.0f));
        action_buf_[2] = float_to_f16(clamp_f(throttle, 0.0f, 1.0f));
        action_buf_[3] = float_to_f16(clamp_f(boost, 0.0f, 1.0f));
        action_buf_[4] = float_to_f16(clamp_f(strafe, -1.0f, 1.0f));

        const int next = 1 - cur_;
        static const char* kInputNames[4] = {"noise", "action", "k_cache", "v_cache"};
        static const char* kOutputNames[3] = {"rgb", "next_k", "next_v"};
        const OrtValue* inputs[4] = {noise_val_, action_val_, k_val_[cur_], v_val_[cur_]};
        OrtValue* outputs[3] = {rgb_val_, k_val_[next], v_val_[next]};

        const auto t0 = std::chrono::steady_clock::now();
        check(api_->Run(session_, nullptr, kInputNames, inputs, 4, kOutputNames, 3, outputs), "TinyRealm ORT Run");
        const auto t1 = std::chrono::steady_clock::now();
        cur_ = next;

        const uint8_t* lut = f16_to_u8_lut().data();
        const uint16_t* r_plane = rgb_buf_.data();
        const uint16_t* g_plane = rgb_buf_.data() + kPixels;
        const uint16_t* b_plane = rgb_buf_.data() + kPixels * 2;
        for (size_t i = 0; i < kPixels; ++i) {
            const uint32_t r = lut[r_plane[i]];
            const uint32_t g = lut[g_plane[i]];
            const uint32_t b = lut[b_plane[i]];
            argb_out[i] = 0xFF000000u | (r << 16) | (g << 8) | b;
        }
        return std::chrono::duration<float, std::milli>(t1 - t0).count();
    }

    void release_resources() {
        if (!api_) return;
        if (noise_val_) { api_->ReleaseValue(noise_val_); noise_val_ = nullptr; }
        if (action_val_) { api_->ReleaseValue(action_val_); action_val_ = nullptr; }
        if (rgb_val_) { api_->ReleaseValue(rgb_val_); rgb_val_ = nullptr; }
        for (int i = 0; i < 2; ++i) {
            if (k_val_[i]) { api_->ReleaseValue(k_val_[i]); k_val_[i] = nullptr; }
            if (v_val_[i]) { api_->ReleaseValue(v_val_[i]); v_val_[i] = nullptr; }
        }
        if (session_) { api_->ReleaseSession(session_); session_ = nullptr; }
    }

    const OrtApi* api_ = nullptr;
    OrtSession* session_ = nullptr;
    OrtValue* noise_val_ = nullptr;
    OrtValue* action_val_ = nullptr;
    OrtValue* rgb_val_ = nullptr;
    OrtValue* k_val_[2] = {nullptr, nullptr};
    OrtValue* v_val_[2] = {nullptr, nullptr};

    std::vector<uint16_t> noise_buf_;
    std::vector<uint16_t> action_buf_;
    std::vector<uint16_t> rgb_buf_;
    std::vector<uint32_t> argb_buf_;
    std::vector<uint16_t> k_buf_[2];
    std::vector<uint16_t> v_buf_[2];

    FastRng rng_;
    int cur_ = 0;
    bool seed_loaded_ = false;
};

} // namespace runlocal
