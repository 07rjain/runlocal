#include <jni.h>
#include <zlib.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <functional>
#include <limits>
#include <memory>
#include <mutex>
#include <random>
#include <stdexcept>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define WOOF_NEON 1
#endif

// Native C++17 + ARM NEON inference engine for Underdog Woof (woof_int8.npz).
// Ported from the reference NumPy runtime under the Underdog Non-Commercial License 1.0.
// See app/src/main/assets/licenses/UNDERDOG-WOOF-LICENSE and UNDERDOG-WOOF-NOTICE.

namespace {

constexpr float kF32Eps = 1.1920928955078125e-7f;
constexpr double kPi = 3.14159265358979323846;

// --- Minimal JSON parser (only for __tree__ metadata in woof_int8.npz) ---
struct Json {
    enum Type { Null, Bool, Number, String, Array, Object } type = Null;
    double num = 0;
    std::string str;
    std::vector<Json> arr;
    std::unordered_map<std::string, Json> obj;

    const Json& at(const std::string& k) const {
        auto it = obj.find(k);
        if (it == obj.end()) throw std::runtime_error("Missing key in Woof metadata: " + k);
        return it->second;
    }
    bool has(const std::string& k) const { return obj.find(k) != obj.end(); }
    int as_int() const { return static_cast<int>(std::llround(num)); }
    float as_float() const { return static_cast<float>(num); }
};

class JsonParser {
    const std::string& s_;
    size_t i_ = 0;
    void ws() { while (i_ < s_.size() && (s_[i_] == ' ' || s_[i_] == '\t' || s_[i_] == '\n' || s_[i_] == '\r')) ++i_; }
    char peek() { ws(); return i_ < s_.size() ? s_[i_] : '\0'; }
    char next() { ws(); if (i_ >= s_.size()) throw std::runtime_error("Unexpected EOF in Woof metadata"); return s_[i_++]; }
    std::string parse_str() {
        if (next() != '"') throw std::runtime_error("Expected string in Woof metadata");
        std::string out;
        while (i_ < s_.size()) {
            char c = s_[i_++];
            if (c == '"') return out;
            if (c == '\\') {
                if (i_ >= s_.size()) break;
                char e = s_[i_++];
                switch (e) {
                    case '"': out.push_back('"'); break;
                    case '\\': out.push_back('\\'); break;
                    case '/': out.push_back('/'); break;
                    case 'n': out.push_back('\n'); break;
                    case 'r': out.push_back('\r'); break;
                    case 't': out.push_back('\t'); break;
                    case 'u': {
                        if (i_ + 4 > s_.size()) throw std::runtime_error("Bad unicode escape");
                        unsigned cp = std::stoul(s_.substr(i_, 4), nullptr, 16);
                        i_ += 4;
                        if (cp < 0x80) out.push_back(static_cast<char>(cp));
                        else if (cp < 0x800) { out.push_back(static_cast<char>(0xC0 | (cp >> 6))); out.push_back(static_cast<char>(0x80 | (cp & 0x3F))); }
                        else { out.push_back(static_cast<char>(0xE0 | (cp >> 12))); out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F))); out.push_back(static_cast<char>(0x80 | (cp & 0x3F))); }
                        break;
                    }
                    default: out.push_back(e); break;
                }
            } else {
                out.push_back(c);
            }
        }
        throw std::runtime_error("Unterminated string in Woof metadata");
    }
public:
    explicit JsonParser(const std::string& s) : s_(s) {}
    Json parse() {
        char c = peek();
        if (c == '{') {
            next();
            Json j; j.type = Json::Object;
            if (peek() == '}') { next(); return j; }
            for (;;) {
                std::string k = parse_str();
                if (next() != ':') throw std::runtime_error("Expected ':' in Woof metadata");
                j.obj.emplace(std::move(k), parse());
                char sep = next();
                if (sep == '}') break;
                if (sep != ',') throw std::runtime_error("Expected ',' or '}' in Woof metadata");
            }
            return j;
        }
        if (c == '[') {
            next();
            Json j; j.type = Json::Array;
            if (peek() == ']') { next(); return j; }
            for (;;) {
                j.arr.push_back(parse());
                char sep = next();
                if (sep == ']') break;
                if (sep != ',') throw std::runtime_error("Expected ',' or ']' in Woof metadata");
            }
            return j;
        }
        if (c == '"') { Json j; j.type = Json::String; j.str = parse_str(); return j; }
        if (c == 't' && s_.compare(i_, 4, "true") == 0) { i_ += 4; Json j; j.type = Json::Bool; j.num = 1; return j; }
        if (c == 'f' && s_.compare(i_, 5, "false") == 0) { i_ += 5; Json j; j.type = Json::Bool; j.num = 0; return j; }
        if (c == 'n' && s_.compare(i_, 4, "null") == 0) { i_ += 4; return Json{}; }
        size_t start = i_;
        if (s_[i_] == '-') ++i_;
        while (i_ < s_.size() && ((s_[i_] >= '0' && s_[i_] <= '9') || s_[i_] == '.' || s_[i_] == 'e' || s_[i_] == 'E' || s_[i_] == '+' || s_[i_] == '-')) ++i_;
        if (i_ == start) throw std::runtime_error("Unexpected token in Woof metadata");
        Json j; j.type = Json::Number;
        j.num = std::stod(s_.substr(start, i_ - start));
        return j;
    }
};

// --- Minimal ZIP (.npz) + NPY reader ---
struct NpyArray {
    std::string descr;
    std::vector<size_t> shape;
    std::vector<uint8_t> data;
    size_t count() const {
        size_t c = 1;
        for (size_t d : shape) c *= d;
        return c;
    }
};

static inline float fp16_to_fp32(uint16_t h) {
    uint32_t sign = static_cast<uint32_t>(h & 0x8000u) << 16;
    uint32_t exp = (h >> 10) & 0x1Fu;
    uint32_t mant = h & 0x03FFu;
    uint32_t out = 0;
    if (exp == 0) {
        if (mant != 0) {
            exp = 1;
            while ((mant & 0x0400u) == 0) { mant <<= 1; --exp; }
            mant &= 0x03FFu;
            out = sign | ((exp + 112u) << 23) | (mant << 13);
        } else {
            out = sign;
        }
    } else if (exp == 31) {
        out = sign | 0x7F800000u | (mant << 13);
    } else {
        out = sign | ((exp + 112u) << 23) | (mant << 13);
    }
    float f;
    std::memcpy(&f, &out, sizeof(f));
    return f;
}

static std::vector<float> npy_to_f32(const NpyArray& a) {
    const size_t n = a.count();
    std::vector<float> out(n);
    if (a.descr == "<f4" || a.descr == "=f4") {
        if (a.data.size() < n * 4) throw std::runtime_error("Truncated f32 tensor");
        std::memcpy(out.data(), a.data.data(), n * 4);
    } else if (a.descr == "<f2" || a.descr == "=f2") {
        if (a.data.size() < n * 2) throw std::runtime_error("Truncated f16 tensor");
        const auto* src = reinterpret_cast<const uint16_t*>(a.data.data());
        for (size_t i = 0; i < n; ++i) out[i] = fp16_to_fp32(src[i]);
    } else if (a.descr == "|i1" || a.descr == "<i1") {
        if (a.data.size() < n) throw std::runtime_error("Truncated i8 tensor");
        const auto* src = reinterpret_cast<const int8_t*>(a.data.data());
        for (size_t i = 0; i < n; ++i) out[i] = static_cast<float>(src[i]);
    } else if (a.descr == "<f8") {
        if (a.data.size() < n * 8) throw std::runtime_error("Truncated f64 tensor");
        const auto* src = reinterpret_cast<const double*>(a.data.data());
        for (size_t i = 0; i < n; ++i) out[i] = static_cast<float>(src[i]);
    } else {
        throw std::runtime_error("Unsupported Woof tensor dtype: " + a.descr);
    }
    return out;
}

static std::vector<int8_t> npy_to_i8(const NpyArray& a) {
    const size_t n = a.count();
    if (a.descr != "|i1" && a.descr != "<i1") throw std::runtime_error("Expected int8 tensor, got " + a.descr);
    if (a.data.size() < n) throw std::runtime_error("Truncated int8 tensor");
    std::vector<int8_t> out(n);
    std::memcpy(out.data(), a.data.data(), n);
    return out;
}

static std::string npy_to_string(const NpyArray& a) {
    if (a.descr.rfind("<U", 0) == 0) {
        size_t chars = a.data.size() / 4;
        const auto* u32 = reinterpret_cast<const uint32_t*>(a.data.data());
        std::string out;
        out.reserve(chars);
        for (size_t i = 0; i < chars; ++i) {
            uint32_t cp = u32[i];
            if (cp == 0) break;
            if (cp < 0x80) out.push_back(static_cast<char>(cp));
            else if (cp < 0x800) { out.push_back(static_cast<char>(0xC0 | (cp >> 6))); out.push_back(static_cast<char>(0x80 | (cp & 0x3F))); }
            else { out.push_back(static_cast<char>(0xE0 | (cp >> 12))); out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F))); out.push_back(static_cast<char>(0x80 | (cp & 0x3F))); }
        }
        return out;
    }
    return std::string(reinterpret_cast<const char*>(a.data.data()), a.data.size());
}

static NpyArray parse_npy(const uint8_t* bytes, size_t len) {
    if (len < 10 || std::memcmp(bytes, "\x93NUMPY", 6) != 0) throw std::runtime_error("Invalid NPY header");
    uint8_t major = bytes[6];
    size_t hdr_len = 0, hdr_off = 0;
    if (major == 1) {
        hdr_len = static_cast<size_t>(bytes[8]) | (static_cast<size_t>(bytes[9]) << 8);
        hdr_off = 10;
    } else if (major == 2 || major == 3) {
        if (len < 12) throw std::runtime_error("Invalid NPY v2 header");
        hdr_len = static_cast<size_t>(bytes[8]) | (static_cast<size_t>(bytes[9]) << 8) |
                  (static_cast<size_t>(bytes[10]) << 16) | (static_cast<size_t>(bytes[11]) << 24);
        hdr_off = 12;
    } else {
        throw std::runtime_error("Unsupported NPY version");
    }
    if (hdr_off + hdr_len > len) throw std::runtime_error("Truncated NPY header");
    std::string hdr(reinterpret_cast<const char*>(bytes + hdr_off), hdr_len);

    NpyArray arr;
    auto dp = hdr.find("'descr'");
    if (dp == std::string::npos) throw std::runtime_error("Missing NPY descr");
    auto q1 = hdr.find('\'', hdr.find(':', dp) + 1);
    auto q2 = hdr.find('\'', q1 + 1);
    arr.descr = hdr.substr(q1 + 1, q2 - q1 - 1);

    auto sp = hdr.find("'shape'");
    if (sp == std::string::npos) throw std::runtime_error("Missing NPY shape");
    auto p1 = hdr.find('(', sp);
    auto p2 = hdr.find(')', p1);
    std::string shp = hdr.substr(p1 + 1, p2 - p1 - 1);
    size_t cur = 0;
    while (cur < shp.size()) {
        while (cur < shp.size() && (shp[cur] == ' ' || shp[cur] == ',')) ++cur;
        if (cur >= shp.size()) break;
        size_t end = cur;
        while (end < shp.size() && shp[end] >= '0' && shp[end] <= '9') ++end;
        if (end > cur) arr.shape.push_back(std::stoull(shp.substr(cur, end - cur)));
        cur = end;
    }
    const size_t data_off = hdr_off + hdr_len;
    arr.data.assign(bytes + data_off, bytes + len);
    return arr;
}

static uint16_t rd16(const uint8_t* p) { return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8); }
static uint32_t rd32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

static std::unordered_map<std::string, NpyArray> load_npz(const std::string& path) {
    std::ifstream in(path, std::ios::binary | std::ios::ate);
    if (!in) throw std::runtime_error("Could not open Woof weights file.");
    const std::streamsize fsize = in.tellg();
    if (fsize < 22 || fsize > 256LL * 1024 * 1024) throw std::runtime_error("Invalid Woof weights file size.");
    in.seekg(0, std::ios::beg);
    std::vector<uint8_t> buf(static_cast<size_t>(fsize));
    if (!in.read(reinterpret_cast<char*>(buf.data()), fsize)) throw std::runtime_error("Could not read Woof weights file.");

    // Find End-of-Central-Directory (EOCD)
    size_t eocd = std::string::npos;
    const size_t min_pos = buf.size() > 65557 ? buf.size() - 65557 : 0;
    for (size_t i = buf.size() - 22; ; --i) {
        if (rd32(buf.data() + i) == 0x06054b50u) { eocd = i; break; }
        if (i == min_pos) break;
    }
    if (eocd == std::string::npos) throw std::runtime_error("Invalid NPZ archive (missing EOCD).");
    const uint16_t count = rd16(buf.data() + eocd + 10);
    const uint32_t cd_off = rd32(buf.data() + eocd + 16);

    std::unordered_map<std::string, NpyArray> result;
    result.reserve(count);
    size_t pos = cd_off;
    for (uint16_t idx = 0; idx < count; ++idx) {
        if (pos + 46 > buf.size() || rd32(buf.data() + pos) != 0x02014b50u)
            throw std::runtime_error("Corrupt NPZ central directory.");
        const uint16_t method = rd16(buf.data() + pos + 10);
        const uint32_t comp_size = rd32(buf.data() + pos + 20);
        const uint32_t uncomp_size = rd32(buf.data() + pos + 24);
        const uint16_t nlen = rd16(buf.data() + pos + 28);
        const uint16_t elen = rd16(buf.data() + pos + 30);
        const uint16_t clen = rd16(buf.data() + pos + 32);
        const uint32_t lhdr = rd32(buf.data() + pos + 42);
        std::string name(reinterpret_cast<const char*>(buf.data() + pos + 46), nlen);
        pos += 46 + nlen + elen + clen;

        if (lhdr + 30 > buf.size() || rd32(buf.data() + lhdr) != 0x04034b50u)
            throw std::runtime_error("Corrupt NPZ local header.");
        const uint16_t lnlen = rd16(buf.data() + lhdr + 26);
        const uint16_t lelen = rd16(buf.data() + lhdr + 28);
        const size_t data_off = static_cast<size_t>(lhdr) + 30 + lnlen + lelen;
        if (data_off + comp_size > buf.size()) throw std::runtime_error("Truncated NPZ member.");

        if (name.size() > 4 && name.compare(name.size() - 4, 4, ".npy") == 0) {
            name.resize(name.size() - 4);
        }
        if (method == 0) {
            result.emplace(std::move(name), parse_npy(buf.data() + data_off, uncomp_size));
        } else if (method == 8) {
            std::vector<uint8_t> inflated(uncomp_size);
            z_stream zs{};
            if (inflateInit2(&zs, -MAX_WBITS) != Z_OK) throw std::runtime_error("zlib init failed");
            zs.next_in = const_cast<Bytef*>(buf.data() + data_off);
            zs.avail_in = comp_size;
            zs.next_out = inflated.data();
            zs.avail_out = uncomp_size;
            int rc = inflate(&zs, Z_FINISH);
            inflateEnd(&zs);
            if (rc != Z_STREAM_END) throw std::runtime_error("zlib inflate failed for " + name);
            result.emplace(std::move(name), parse_npy(inflated.data(), inflated.size()));
        } else {
            throw std::runtime_error("Unsupported NPZ compression method");
        }
    }
    return result;
}

// --- SIMD dot products ---
static inline float dot_f32(const float* a, const float* b, size_t n) {
    size_t i = 0;
#ifdef WOOF_NEON
    float32x4_t acc0 = vdupq_n_f32(0.0f);
    float32x4_t acc1 = vdupq_n_f32(0.0f);
    for (; i + 8 <= n; i += 8) {
        acc0 = vfmaq_f32(acc0, vld1q_f32(a + i), vld1q_f32(b + i));
        acc1 = vfmaq_f32(acc1, vld1q_f32(a + i + 4), vld1q_f32(b + i + 4));
    }
    acc0 = vaddq_f32(acc0, acc1);
    float sum = vaddvq_f32(acc0);
#else
    float sum = 0.0f;
#endif
    for (; i < n; ++i) sum += a[i] * b[i];
    return sum;
}

static inline float dot_i8_f32(const int8_t* q, const float* x, size_t n) {
    size_t i = 0;
#ifdef WOOF_NEON
    float32x4_t acc0 = vdupq_n_f32(0.0f);
    float32x4_t acc1 = vdupq_n_f32(0.0f);
    float32x4_t acc2 = vdupq_n_f32(0.0f);
    float32x4_t acc3 = vdupq_n_f32(0.0f);
    for (; i + 16 <= n; i += 16) {
        int8x16_t vq = vld1q_s8(q + i);
        int16x8_t lo16 = vmovl_s8(vget_low_s8(vq));
        int16x8_t hi16 = vmovl_s8(vget_high_s8(vq));
        acc0 = vfmaq_f32(acc0, vcvtq_f32_s32(vmovl_s16(vget_low_s16(lo16))), vld1q_f32(x + i));
        acc1 = vfmaq_f32(acc1, vcvtq_f32_s32(vmovl_s16(vget_high_s16(lo16))), vld1q_f32(x + i + 4));
        acc2 = vfmaq_f32(acc2, vcvtq_f32_s32(vmovl_s16(vget_low_s16(hi16))), vld1q_f32(x + i + 8));
        acc3 = vfmaq_f32(acc3, vcvtq_f32_s32(vmovl_s16(vget_high_s16(hi16))), vld1q_f32(x + i + 12));
    }
    acc0 = vaddq_f32(vaddq_f32(acc0, acc1), vaddq_f32(acc2, acc3));
    float sum = vaddvq_f32(acc0);
#else
    float sum = 0.0f;
#endif
    for (; i < n; ++i) sum += static_cast<float>(q[i]) * x[i];
    return sum;
}

// Persistent lightweight thread pool (avoids OS thread creation per matvec).
class ThreadPool {
    std::vector<std::thread> workers_;
    std::mutex mu_;
    std::condition_variable cv_work_, cv_done_;
    std::function<void(size_t, size_t)> task_;
    size_t total_ = 0, active_workers_ = 0, remaining_ = 0, gen_ = 0;
    bool stop_ = false;

    void worker_loop(size_t id) {
        size_t my_gen = 0;
        for (;;) {
            std::unique_lock<std::mutex> lock(mu_);
            cv_work_.wait(lock, [&]() { return stop_ || gen_ != my_gen; });
            if (stop_) return;
            my_gen = gen_;
            const size_t n_w = active_workers_;
            const size_t tot = total_;
            auto fn = task_;
            lock.unlock();

            if (id < n_w) {
                const size_t chunk = (tot + n_w - 1) / n_w;
                const size_t s = id * chunk;
                const size_t e = std::min(tot, s + chunk);
                if (s < e) fn(s, e);
            }

            lock.lock();
            if (--remaining_ == 0) cv_done_.notify_one();
        }
    }
public:
    explicit ThreadPool(size_t max_threads) {
        if (max_threads > 1) {
            workers_.reserve(max_threads - 1);
            for (size_t i = 1; i < max_threads; ++i) workers_.emplace_back([this, i]() { worker_loop(i); });
        }
    }
    ~ThreadPool() {
        {
            std::lock_guard<std::mutex> lock(mu_);
            stop_ = true;
        }
        cv_work_.notify_all();
        for (auto& w : workers_) if (w.joinable()) w.join();
    }
    template <typename Fn>
    void run(size_t count, int threads, Fn&& fn) {
        const size_t max_w = workers_.size() + 1;
        const size_t n_w = std::min({ static_cast<size_t>(threads), max_w, count / 64 });
        if (n_w <= 1) { fn(0, count); return; }
        {
            std::lock_guard<std::mutex> lock(mu_);
            task_ = std::ref(fn);
            total_ = count;
            active_workers_ = n_w;
            remaining_ = workers_.size();
            ++gen_;
        }
        cv_work_.notify_all();
        const size_t chunk = (count + n_w - 1) / n_w;
        fn(0, std::min(count, chunk));
        std::unique_lock<std::mutex> lock(mu_);
        cv_done_.wait(lock, [&]() { return remaining_ == 0; });
        task_ = nullptr;
    }
};

static ThreadPool& woof_pool() {
    static ThreadPool pool(std::clamp<size_t>(std::thread::hardware_concurrency(), 1, 6));
    return pool;
}

template <typename Fn>
static void parallel_for(size_t count, int threads, Fn&& fn) {
    if (threads <= 1 || count < 128) { fn(0, count); return; }
    woof_pool().run(count, threads, std::forward<Fn>(fn));
}

// --- Linear layer (keeps int8 weights directly in memory: 4x smaller & faster!) ---
struct Linear {
    size_t out_dim = 0;
    size_t in_dim = 0;
    bool quantized = false;
    std::vector<int8_t> q;
    std::vector<float> s;
    std::vector<float> w;
    std::vector<float> b;

    void matvec(const float* x, float* y, float scale_x = 1.0f, int threads = 1) const {
        const bool has_b = !b.empty();
        if (quantized) {
            auto work = [&](size_t start, size_t end) {
                for (size_t r = start; r < end; ++r) {
                    float v = dot_i8_f32(q.data() + r * in_dim, x, in_dim) * (s[r] * scale_x);
                    y[r] = has_b ? (v + b[r]) : v;
                }
            };
            if (out_dim * in_dim >= 200000) parallel_for(out_dim, threads, work);
            else work(0, out_dim);
        } else {
            auto work = [&](size_t start, size_t end) {
                for (size_t r = start; r < end; ++r) {
                    float v = dot_f32(w.data() + r * in_dim, x, in_dim) * scale_x;
                    y[r] = has_b ? (v + b[r]) : v;
                }
            };
            if (out_dim * in_dim >= 200000) parallel_for(out_dim, threads, work);
            else work(0, out_dim);
        }
    }

    // X: (T, in_dim) -> Y: (T, out_dim)
    void matmul(const float* x, size_t T, float* y, int threads = 1) const {
        auto work = [&](size_t start, size_t end) {
            for (size_t t = start; t < end; ++t) {
                matvec(x + t * in_dim, y + t * out_dim, 1.0f, 1);
            }
        };
        if (T * out_dim * in_dim >= 250000 && T >= 4) parallel_for(T, threads, work);
        else {
            for (size_t t = 0; t < T; ++t) matvec(x + t * in_dim, y + t * out_dim, 1.0f, threads);
        }
    }
};

static const NpyArray& lookup(const std::unordered_map<std::string, NpyArray>& npz, const Json& node) {
    const std::string& key = node.at("@").str;
    auto it = npz.find(key);
    if (it == npz.end()) throw std::runtime_error("Missing array in Woof weights: " + key);
    return it->second;
}

static Linear load_linear(const std::unordered_map<std::string, NpyArray>& npz, const Json& e) {
    Linear lin;
    if (e.has("q")) {
        const auto& qa = lookup(npz, e.at("q"));
        lin.quantized = true;
        lin.out_dim = qa.shape[0];
        lin.in_dim = qa.shape[1];
        lin.q = npy_to_i8(qa);
        lin.s = npy_to_f32(lookup(npz, e.at("s")));
    } else {
        const auto& wa = lookup(npz, e.at("w"));
        lin.quantized = false;
        lin.out_dim = wa.shape[0];
        lin.in_dim = wa.shape[1];
        lin.w = npy_to_f32(wa);
    }
    if (e.has("b") && e.at("b").type != Json::Null) {
        lin.b = npy_to_f32(lookup(npz, e.at("b")));
    }
    return lin;
}

struct TensorF32 {
    std::vector<size_t> shape;
    std::vector<float> data;
};

static TensorF32 deq_tensor(const std::unordered_map<std::string, NpyArray>& npz, const Json& node) {
    if (node.has("@")) {
        const auto& a = lookup(npz, node);
        return { a.shape, npy_to_f32(a) };
    }
    const auto& qa = lookup(npz, node.at("q8"));
    const auto& sa = lookup(npz, node.at("s"));
    const int axis = node.at("axis").as_int();
    const size_t g = static_cast<size_t>(node.at("g").as_int());
    std::vector<size_t> shape;
    for (const auto& d : node.at("shape").arr) shape.push_back(static_cast<size_t>(d.as_int()));

    const auto q = npy_to_i8(qa);
    const auto s = npy_to_f32(sa);
    const size_t rows = qa.shape[0];
    const size_t cols = qa.shape[1];
    const size_t ng = sa.shape[1];

    // Unpack (rows, cols) where rows == shape[axis]
    std::vector<float> flat(rows * cols);
    for (size_t r = 0; r < rows; ++r) {
        const int8_t* qr = q.data() + r * cols;
        const float* sr = s.data() + r * ng;
        float* out = flat.data() + r * cols;
        for (size_t c = 0; c < cols; ++c) {
            out[c] = static_cast<float>(qr[c]) * sr[c / g];
        }
    }
    if (axis == 0) return { shape, std::move(flat) };

    // moveaxis(0 -> axis) for 1D/2D/3D tensors
    const size_t rank = shape.size();
    size_t total = 1;
    for (size_t d : shape) total *= d;
    std::vector<float> out(total);
    std::vector<size_t> dst_strides(rank, 1);
    for (int d = static_cast<int>(rank) - 2; d >= 0; --d) dst_strides[d] = dst_strides[d + 1] * shape[d + 1];

    std::vector<size_t> rest_dims;
    for (size_t d = 0; d < rank; ++d) if (static_cast<int>(d) != axis) rest_dims.push_back(shape[d]);
    std::vector<size_t> rest_strides(rest_dims.size(), 1);
    for (int d = static_cast<int>(rest_dims.size()) - 2; d >= 0; --d) rest_strides[d] = rest_strides[d + 1] * rest_dims[d + 1];

    for (size_t r = 0; r < rows; ++r) {
        for (size_t c = 0; c < cols; ++c) {
            size_t rem = c;
            size_t dst_idx = r * dst_strides[axis];
            size_t ri = 0;
            for (size_t d = 0; d < rank; ++d) {
                if (static_cast<int>(d) == axis) continue;
                size_t coord = rem / rest_strides[ri];
                rem %= rest_strides[ri];
                dst_idx += coord * dst_strides[d];
                ++ri;
            }
            out[dst_idx] = flat[r * cols + c];
        }
    }
    return { shape, std::move(out) };
}

static inline float silu(float x) { return x / (1.0f + std::exp(-x)); }

static inline float approx_erf(float x) {
    float a = std::fabs(x);
    float t = 1.0f / (1.0f + 0.3275911f * a);
    float y = 1.0f - (((((1.061405429f * t - 1.453152027f) * t) + 1.421413741f) * t - 0.284496736f) * t + 0.254829592f) * t * std::exp(-a * a);
    return std::copysign(y, x);
}

static inline float gelu(float x) {
    constexpr float kInvSqrt2 = 0.7071067811865475f;
    return 0.5f * x * (1.0f + approx_erf(x * kInvSqrt2));
}

static void layer_norm_inplace(float* h, size_t n, float eps = 1e-5f, const float* w = nullptr, const float* b = nullptr) {
    float sum = 0.0f;
    for (size_t i = 0; i < n; ++i) sum += h[i];
    float mu = sum / static_cast<float>(n);
    float sq = 0.0f;
    for (size_t i = 0; i < n; ++i) { float c = h[i] - mu; h[i] = c; sq += c * c; }
    float inv = 1.0f / std::sqrt(sq / static_cast<float>(n) + eps);
    if (w && b) {
        for (size_t i = 0; i < n; ++i) h[i] = h[i] * inv * w[i] + b[i];
    } else {
        for (size_t i = 0; i < n; ++i) h[i] *= inv;
    }
}

// Exact match to PyTorch's MT19937 Box-Muller randn(n)
class TorchRandn {
    std::mt19937 rng_;
public:
    explicit TorchRandn(uint32_t seed = 0) : rng_(seed) {}
    void seed(uint32_t s) { rng_.seed(s); }
    void fill(float* out, size_t n) {
        std::vector<double> u(n);
        for (size_t i = 0; i < n; ++i) u[i] = static_cast<double>(rng_() & 0xFFFFFFu) * (1.0 / 16777216.0);
        for (size_t base = 0; base + 16 <= n; base += 16) {
            for (size_t j = 0; j < 8; ++j) {
                double r = std::sqrt(-2.0 * std::log(1.0 - u[base + j]));
                double th = 2.0 * kPi * u[base + 8 + j];
                out[base + j] = static_cast<float>(r * std::cos(th));
                out[base + 8 + j] = static_cast<float>(r * std::sin(th));
            }
        }
    }
};

struct CancelHook {
    JNIEnv* env;
    jobject obj;
    jmethodID method;
    void check() const {
        if (!obj || !method) return;
        if (env->CallBooleanMethod(obj, method)) throw std::runtime_error("SPEECH_CANCELLED");
        if (env->ExceptionCheck()) throw std::runtime_error("SPEECH_CANCELLED");
    }
};

// --- Speech Transformer + Flow Head ---
struct SpeechLayer { Linear wqkv, wo, w1, w2; };
struct HeadBlock { Linear w1, w2; };

struct SpeechModel {
    size_t L = 0, d = 0, H = 0, Dh = 0, ff = 0, hw = 0, latent = 0, depth = 0, max_len = 1100;
    float scale = 1.0f;
    std::vector<SpeechLayer> layers;
    Linear ce, ada, lat_in, h_inp, h_out;
    std::vector<HeadBlock> hblocks;
    std::vector<float> text_emb; // (V, d)
    size_t vocab_size = 0;
    std::vector<float> bos;      // (d,)
    std::vector<float> cos_tab, sin_tab; // (max_len, Dh)
    // KV cache: [L][2][H][max_len][Dh]
    std::vector<float> kv;

    void init(const std::unordered_map<std::string, NpyArray>& npz, const Json& st) {
        const auto& c = st.at("cfg");
        L = c.at("L").as_int(); d = c.at("d").as_int(); H = c.at("H").as_int();
        ff = c.at("ff").as_int(); hw = c.at("hw").as_int(); latent = c.at("latent").as_int();
        depth = c.at("depth").as_int();
        Dh = d / H;
        scale = 1.0f / std::sqrt(static_cast<float>(Dh));
        layers.resize(L);
        for (size_t i = 0; i < L; ++i) {
            const auto& arr = st.at("layers").arr[i].arr;
            layers[i].wqkv = load_linear(npz, arr[0]);
            layers[i].wo = load_linear(npz, arr[1]);
            layers[i].w1 = load_linear(npz, arr[2]);
            layers[i].w2 = load_linear(npz, arr[3]);
        }
        ce = load_linear(npz, st.at("ce"));
        ada = load_linear(npz, st.at("ada"));
        lat_in = load_linear(npz, st.at("lat_in"));
        h_inp = load_linear(npz, st.at("h_inp"));
        h_out = load_linear(npz, st.at("h_out"));
        hblocks.resize(depth);
        for (size_t j = 0; j < depth; ++j) {
            const auto& arr = st.at("hblocks").arr[j].arr;
            hblocks[j].w1 = load_linear(npz, arr[0]);
            hblocks[j].w2 = load_linear(npz, arr[1]);
        }
        const auto& te = lookup(npz, st.at("text_emb"));
        vocab_size = te.shape[0];
        text_emb = npy_to_f32(te);
        bos = npy_to_f32(lookup(npz, st.at("bos")));

        float rope_base = c.at("rope_base").as_float();
        cos_tab.resize(max_len * Dh);
        sin_tab.resize(max_len * Dh);
        const size_t h2 = Dh / 2;
        std::vector<float> inv(h2);
        for (size_t k = 0; k < h2; ++k) inv[k] = 1.0f / std::pow(rope_base, static_cast<float>(2 * k) / static_cast<float>(Dh));
        for (size_t p = 0; p < max_len; ++p) {
            for (size_t k = 0; k < h2; ++k) {
                float a = static_cast<float>(p) * inv[k];
                float cs = std::cos(a), sn = std::sin(a);
                cos_tab[p * Dh + k] = cs; cos_tab[p * Dh + h2 + k] = cs;
                sin_tab[p * Dh + k] = -sn; sin_tab[p * Dh + h2 + k] = sn;
            }
        }
        kv.resize(L * 2 * H * max_len * Dh, 0.0f);
    }

    float* kv_ptr(size_t layer, size_t is_v, size_t head, size_t pos) {
        return kv.data() + ((((layer * 2 + is_v) * H + head) * max_len + pos) * Dh);
    }

    static float rinv(const float* x, size_t n) {
        return 1.0f / std::sqrt(dot_f32(x, x, n) / static_cast<float>(n) + kF32Eps);
    }

    void prefix_block(size_t i, std::vector<float>& x, size_t n, int threads, const CancelHook& cancel) {
        cancel.check();
        const auto& lay = layers[i];
        const size_t h2 = Dh / 2;
        std::vector<float> xn(n * d);
        for (size_t t = 0; t < n; ++t) {
            float r = rinv(x.data() + t * d, d);
            for (size_t k = 0; k < d; ++k) xn[t * d + k] = x[t * d + k] * r;
        }
        std::vector<float> qkv(n * 3 * d);
        lay.wqkv.matmul(xn.data(), n, qkv.data(), threads);

        // Apply RoPE to Q and K, store K and V into KV cache
        std::vector<float> Q(H * n * Dh);
        for (size_t t = 0; t < n; ++t) {
            const float* cs = cos_tab.data() + t * Dh;
            const float* sn = sin_tab.data() + t * Dh;
            for (size_t h = 0; h < H; ++h) {
                const float* q_in = qkv.data() + (t * 3 * d) + h * Dh;
                const float* k_in = qkv.data() + (t * 3 * d + d) + h * Dh;
                const float* v_in = qkv.data() + (t * 3 * d + 2 * d) + h * Dh;
                float* q_out = Q.data() + (h * n + t) * Dh;
                float* k_out = kv_ptr(i, 0, h, t);
                float* v_out = kv_ptr(i, 1, h, t);
                for (size_t k = 0; k < h2; ++k) {
                    q_out[k] = q_in[k] * cs[k] + q_in[k + h2] * sn[k];
                    q_out[k + h2] = q_in[k + h2] * cs[k + h2] + q_in[k] * sn[k + h2];
                    k_out[k] = k_in[k] * cs[k] + k_in[k + h2] * sn[k];
                    k_out[k + h2] = k_in[k + h2] * cs[k + h2] + k_in[k] * sn[k + h2];
                }
                std::memcpy(v_out, v_in, Dh * sizeof(float));
            }
        }
        std::vector<float> attn(n * d, 0.0f);
        std::vector<float> scores(n);
        for (size_t h = 0; h < H; ++h) {
            for (size_t t = 0; t < n; ++t) {
                const float* qt = Q.data() + (h * n + t) * Dh;
                float mx = -std::numeric_limits<float>::infinity();
                for (size_t j = 0; j <= t; ++j) {
                    float sc = dot_f32(qt, kv_ptr(i, 0, h, j), Dh) * scale;
                    scores[j] = sc;
                    if (sc > mx) mx = sc;
                }
                float sum = 0.0f;
                for (size_t j = 0; j <= t; ++j) { scores[j] = std::exp(scores[j] - mx); sum += scores[j]; }
                float inv_s = 1.0f / sum;
                float* out = attn.data() + t * d + h * Dh;
                for (size_t j = 0; j <= t; ++j) {
                    float w = scores[j] * inv_s;
                    const float* vj = kv_ptr(i, 1, h, j);
                    for (size_t k = 0; k < Dh; ++k) out[k] += w * vj[k];
                }
            }
        }
        std::vector<float> proj(n * d);
        lay.wo.matmul(attn.data(), n, proj.data(), threads);
        for (size_t k = 0; k < n * d; ++k) x[k] += proj[k];

        for (size_t t = 0; t < n; ++t) {
            float r = rinv(x.data() + t * d, d);
            for (size_t k = 0; k < d; ++k) xn[t * d + k] = x[t * d + k] * r;
        }
        std::vector<float> gu(n * 2 * ff);
        lay.w1.matmul(xn.data(), n, gu.data(), threads);
        std::vector<float> gated(n * ff);
        for (size_t t = 0; t < n; ++t) {
            const float* row = gu.data() + t * 2 * ff;
            float* g_out = gated.data() + t * ff;
            for (size_t k = 0; k < ff; ++k) g_out[k] = silu(row[k]) * row[ff + k];
        }
        lay.w2.matmul(gated.data(), n, proj.data(), threads);
        for (size_t k = 0; k < n * d; ++k) x[k] += proj[k];
    }

    void decode_block(size_t i, float* x, size_t p, int threads, std::vector<float>& scratch, const CancelHook& cancel) {
        cancel.check();
        const auto& lay = layers[i];
        const size_t h2 = Dh / 2;
        float* qkv = scratch.data(); // 3*d
        float* attn = qkv + 3 * d;   // d
        float* proj = attn + d;      // d
        float* gu = proj + d;        // 2*ff
        float* gated = gu + 2 * ff;  // ff
        float* scores = gated + ff;  // max_len

        lay.wqkv.matvec(x, qkv, rinv(x, d), threads);
        const float* cs = cos_tab.data() + p * Dh;
        const float* sn = sin_tab.data() + p * Dh;

        std::fill(attn, attn + d, 0.0f);
        for (size_t h = 0; h < H; ++h) {
            const float* q_in = qkv + h * Dh;
            const float* k_in = qkv + d + h * Dh;
            const float* v_in = qkv + 2 * d + h * Dh;
            float q_rot[256];
            float* k_dst = kv_ptr(i, 0, h, p);
            float* v_dst = kv_ptr(i, 1, h, p);
            for (size_t k = 0; k < h2; ++k) {
                q_rot[k] = q_in[k] * cs[k] + q_in[k + h2] * sn[k];
                q_rot[k + h2] = q_in[k + h2] * cs[k + h2] + q_in[k] * sn[k + h2];
                k_dst[k] = k_in[k] * cs[k] + k_in[k + h2] * sn[k];
                k_dst[k + h2] = k_in[k + h2] * cs[k + h2] + k_in[k] * sn[k + h2];
            }
            std::memcpy(v_dst, v_in, Dh * sizeof(float));

            float mx = -std::numeric_limits<float>::infinity();
            for (size_t j = 0; j <= p; ++j) {
                float sc = dot_f32(kv_ptr(i, 0, h, j), q_rot, Dh) * scale;
                scores[j] = sc;
                if (sc > mx) mx = sc;
            }
            float sum = 0.0f;
            for (size_t j = 0; j <= p; ++j) { scores[j] = std::exp(scores[j] - mx); sum += scores[j]; }
            float inv_s = 1.0f / sum;
            float* out = attn + h * Dh;
            for (size_t j = 0; j <= p; ++j) {
                float w = scores[j] * inv_s;
                const float* vj = kv_ptr(i, 1, h, j);
                for (size_t k = 0; k < Dh; ++k) out[k] += w * vj[k];
            }
        }
        lay.wo.matvec(attn, proj, 1.0f, threads);
        for (size_t k = 0; k < d; ++k) x[k] += proj[k];

        lay.w1.matvec(x, gu, rinv(x, d), threads);
        for (size_t k = 0; k < ff; ++k) gated[k] = silu(gu[k]) * gu[ff + k];
        lay.w2.matvec(gated, proj, 1.0f, threads);
        for (size_t k = 0; k < d; ++k) x[k] += proj[k];
    }

    float cond(const float* x, float* s_out) const {
        std::vector<float> tmp(hw + 1);
        ce.matvec(x, tmp.data(), rinv(x, d), 1);
        for (size_t k = 0; k < hw; ++k) s_out[k] = silu(tmp[k]);
        return tmp[hw];
    }

    void head(const float* s, const float* z, float* out) const {
        std::vector<float> A(ada.out_dim);
        ada.matvec(s, A.data());
        std::vector<float> h(hw);
        h_inp.matvec(z, h.data());
        std::vector<float> y(hw), mid(hblocks[0].w1.out_dim), delta(hw);
        for (size_t j = 0; j < depth; ++j) {
            size_t o = 3 * hw * j;
            std::memcpy(y.data(), h.data(), hw * sizeof(float));
            layer_norm_inplace(y.data(), hw);
            for (size_t k = 0; k < hw; ++k) y[k] = A[o + k] + y[k] * A[o + hw + k];
            hblocks[j].w1.matvec(y.data(), mid.data());
            for (float& v : mid) v = silu(v);
            hblocks[j].w2.matvec(mid.data(), delta.data());
            for (size_t k = 0; k < hw; ++k) h[k] += A[o + 2 * hw + k] * delta[k];
        }
        size_t o = 3 * hw * depth;
        layer_norm_inplace(h.data(), hw);
        for (size_t k = 0; k < hw; ++k) y[k] = A[o + k] + h[k] * A[o + hw + k];
        h_out.matvec(y.data(), out);
    }

    std::vector<float> generate(const std::vector<float>& voice, size_t voice_rows, const std::vector<int>& text_ids,
                                size_t frames_max, float temp, float eos_thresh, TorchRandn& rng, int threads,
                                const CancelHook& cancel) {
        const size_t p0 = voice_rows + text_ids.size() + 1;
        if (p0 >= max_len) throw std::runtime_error("Text piece is too long for Woof.");
        std::vector<float> x(p0 * d);
        std::memcpy(x.data(), voice.data(), voice_rows * d * sizeof(float));
        for (size_t t = 0; t < text_ids.size(); ++t) {
            size_t idx = static_cast<size_t>(std::clamp(text_ids[t], 0, static_cast<int>(vocab_size) - 1));
            std::memcpy(x.data() + (voice_rows + t) * d, text_emb.data() + idx * d, d * sizeof(float));
        }
        std::memcpy(x.data() + (p0 - 1) * d, bos.data(), d * sizeof(float));

        for (size_t i = 0; i < L; ++i) prefix_block(i, x, p0, threads, cancel);

        std::vector<float> cur(d);
        std::memcpy(cur.data(), x.data() + (p0 - 1) * d, d * sizeof(float));
        std::vector<float> s(hw);
        float e = cond(cur.data(), s.data());
        const float eos_t = std::log(eos_thresh / (1.0f - eos_thresh));
        const size_t limit = std::min(frames_max, max_len - p0);

        std::vector<float> out;
        out.reserve(limit * latent);
        std::vector<float> noise(latent), h_out_v(latent), z(latent);
        std::vector<float> scratch(3 * d + d + d + 2 * ff + ff + max_len);

        for (size_t f = 0; f < limit; ++f) {
            cancel.check();
            if (f > 3 && e > eos_t) break;
            rng.fill(noise.data(), latent);
            for (size_t k = 0; k < latent; ++k) noise[k] *= temp;
            head(s.data(), noise.data(), h_out_v.data());
            for (size_t k = 0; k < latent; ++k) z[k] = noise[k] + h_out_v[k];
            out.insert(out.end(), z.begin(), z.end());

            lat_in.matvec(z.data(), cur.data());
            for (size_t i = 0; i < L; ++i) decode_block(i, cur.data(), p0 + f, threads, scratch, cancel);
            e = cond(cur.data(), s.data());
        }
        return out;
    }
};

// --- Mimi / SEANet Audio Decoder ---
struct Conv1d {
    size_t cout = 0, cin = 0, k = 0;
    std::vector<std::vector<float>> taps; // k x (cout, cin)
    std::vector<float> b;
    std::vector<float> state; // (k - 1, cin)

    void init(const std::unordered_map<std::string, NpyArray>& npz, const Json& st) {
        auto wt = deq_tensor(npz, st.at("w")); // (cout, cin, k)
        cout = wt.shape[0]; cin = wt.shape[1]; k = wt.shape[2];
        b = npy_to_f32(lookup(npz, st.at("b")));
        taps.resize(k);
        for (size_t j = 0; j < k; ++j) {
            taps[j].resize(cout * cin);
            for (size_t o = 0; o < cout; ++o)
                for (size_t c = 0; c < cin; ++c)
                    taps[j][o * cin + c] = wt.data[(o * cin + c) * k + j];
        }
    }
    void reset() { state.assign((k > 1 ? k - 1 : 0) * cin, 0.0f); }
    std::vector<float> run(const float* x, size_t T, const float* res, int threads) {
        std::vector<float> padded;
        const float* src = x;
        if (k > 1) {
            const size_t pad = k - 1;
            padded.resize((pad + T) * cin);
            std::memcpy(padded.data(), state.data(), pad * cin * sizeof(float));
            std::memcpy(padded.data() + pad * cin, x, T * cin * sizeof(float));
            std::memcpy(state.data(), padded.data() + T * cin, pad * cin * sizeof(float));
            src = padded.data();
        }
        std::vector<float> out(T * cout);
        auto work = [&](size_t start, size_t end) {
            for (size_t t = start; t < end; ++t) {
                float* dst = out.data() + t * cout;
                const float* base = res ? (res + t * cout) : nullptr;
                for (size_t o = 0; o < cout; ++o) {
                    float acc = b[o] + (base ? base[o] : 0.0f);
                    for (size_t j = 0; j < k; ++j) {
                        acc += dot_f32(src + (t + j) * cin, taps[j].data() + o * cin, cin);
                    }
                    dst[o] = acc;
                }
            }
        };
        if (T * cout * cin * k >= 300000) parallel_for(T, threads, work);
        else work(0, T);
        return out;
    }
};

struct ConvT1d {
    size_t cin = 0, cout = 0, k = 0, stride = 0, sc = 0;
    std::vector<float> w_t; // (k * cout, cin) transposed for fast NEON dot
    std::vector<float> b;   // (s * cout,)
    std::vector<float> carry; // ((k - s) * cout,)

    void init(const std::unordered_map<std::string, NpyArray>& npz, const Json& st) {
        stride = static_cast<size_t>(st.at("stride").as_int());
        auto wt = deq_tensor(npz, st.at("w")); // (cin, cout, k)
        cin = wt.shape[0]; cout = wt.shape[1]; k = wt.shape[2];
        sc = stride * cout;
        auto b_raw = npy_to_f32(lookup(npz, st.at("b")));
        b.resize(sc);
        for (size_t s = 0; s < stride; ++s) std::memcpy(b.data() + s * cout, b_raw.data(), cout * sizeof(float));
        // Original w.transpose(0, 2, 1).reshape(cin, k * cout) -> transpose to (k * cout, cin)
        const size_t kc = k * cout;
        w_t.resize(kc * cin);
        for (size_t c = 0; c < cin; ++c) {
            for (size_t j = 0; j < k; ++j) {
                for (size_t o = 0; o < cout; ++o) {
                    w_t[(j * cout + o) * cin + c] = wt.data[(c * cout + o) * k + j];
                }
            }
        }
    }
    void reset() { carry.assign((k - stride) * cout, 0.0f); }
    std::vector<float> run(const float* x, size_t T, int threads) {
        const size_t kc = k * cout;
        const size_t tail = kc - sc;
        std::vector<float> Z(T * kc);
        auto work = [&](size_t start, size_t end) {
            for (size_t t = start; t < end; ++t) {
                const float* xt = x + t * cin;
                float* zt = Z.data() + t * kc;
                for (size_t col = 0; col < kc; ++col) zt[col] = dot_f32(xt, w_t.data() + col * cin, cin);
            }
        };
        if (T * kc * cin >= 300000) parallel_for(T, threads, work);
        else work(0, T);

        std::vector<float> out(T * sc);
        for (size_t t = 0; t < T; ++t) {
            float* dst = out.data() + t * sc;
            const float* z0 = Z.data() + t * kc;
            const float* prev = (t == 0) ? carry.data() : (Z.data() + (t - 1) * kc + sc);
            for (size_t j = 0; j < sc; ++j) dst[j] = z0[j] + b[j] + (j < tail ? prev[j] : 0.0f);
        }
        if (tail > 0) std::memcpy(carry.data(), Z.data() + (T - 1) * kc + sc, tail * sizeof(float));
        return out;
    }
};

struct DecTfLayer {
    std::vector<float> ln1_w, ln1_b, ln2_w, ln2_b;
    std::vector<float> qkv, o, fc1, fc2; // stored (out, in)
    size_t D = 0, ff = 0;
};

struct SeanetOp {
    enum Kind { Elu, Conv, ConvT, Res } kind = Elu;
    Conv1d c0, c1;
    ConvT1d ct;
};

struct DecoderModel {
    size_t nh = 0, hd = 0, D = 0, window = 0, chunk = 8, split = 6;
    float eps = 1e-5f;
    std::vector<float> inp_w, inp_b; // inp_w: (D, latent)
    size_t latent = 0;
    std::vector<float> inv_freq;
    std::vector<DecTfLayer> tf;
    std::vector<SeanetOp> ops;

    void init(const std::unordered_map<std::string, NpyArray>& npz, const Json& st) {
        const auto& c = st.at("cfg");
        nh = c.at("heads").as_int(); hd = c.at("head_dim").as_int();
        window = c.at("window").as_int(); eps = c.at("eps").as_float();
        D = nh * hd;
        auto iw = deq_tensor(npz, st.at("inp").arr[0]); // (D, latent)
        latent = iw.shape[1];
        inp_w = std::move(iw.data);
        inp_b = deq_tensor(npz, st.at("inp").arr[1]).data;
        inv_freq = npy_to_f32(lookup(npz, st.at("inv_freq")));

        const auto& tf_arr = st.at("tf").arr;
        tf.resize(tf_arr.size());
        for (size_t i = 0; i < tf_arr.size(); ++i) {
            const auto& l = tf_arr[i];
            tf[i].D = D;
            tf[i].ln1_w = deq_tensor(npz, l.at("ln1").arr[0]).data;
            tf[i].ln1_b = deq_tensor(npz, l.at("ln1").arr[1]).data;
            tf[i].ln2_w = deq_tensor(npz, l.at("ln2").arr[0]).data;
            tf[i].ln2_b = deq_tensor(npz, l.at("ln2").arr[1]).data;
            tf[i].qkv = deq_tensor(npz, l.at("qkv")).data;
            tf[i].o = deq_tensor(npz, l.at("o")).data;
            auto f1 = deq_tensor(npz, l.at("fc1"));
            tf[i].ff = f1.shape[0];
            tf[i].fc1 = std::move(f1.data);
            tf[i].fc2 = deq_tensor(npz, l.at("fc2")).data;
        }
        const auto& s_arr = st.at("seanet").arr;
        ops.resize(s_arr.size());
        for (size_t i = 0; i < s_arr.size(); ++i) {
            const std::string& kind = s_arr[i].arr[0].str;
            if (kind == "elu") ops[i].kind = SeanetOp::Elu;
            else if (kind == "conv") { ops[i].kind = SeanetOp::Conv; ops[i].c0.init(npz, s_arr[i].arr[1]); }
            else if (kind == "convt") { ops[i].kind = SeanetOp::ConvT; ops[i].ct.init(npz, s_arr[i].arr[1]); }
            else if (kind == "res") {
                ops[i].kind = SeanetOp::Res;
                ops[i].c0.init(npz, s_arr[i].arr[1].arr[0]);
                ops[i].c1.init(npz, s_arr[i].arr[1].arr[1]);
            }
        }
    }

    static void matmul_f32(const float* x, size_t T, size_t in_d, const float* w, size_t out_d, float* y, int threads) {
        auto work = [&](size_t start, size_t end) {
            for (size_t t = start; t < end; ++t) {
                const float* xt = x + t * in_d;
                float* yt = y + t * out_d;
                for (size_t o = 0; o < out_d; ++o) yt[o] = dot_f32(xt, w + o * in_d, in_d);
            }
        };
        if (T * out_d * in_d >= 250000) parallel_for(T, threads, work);
        else work(0, T);
    }

    void run_transformer(std::vector<float>& h, size_t T, int threads, const CancelHook& cancel) const {
        const size_t h2 = hd / 2;
        std::vector<float> cos_t(T * hd), sin_t(T * hd);
        for (size_t t = 0; t < T; ++t) {
            for (size_t k = 0; k < h2; ++k) {
                float a = static_cast<float>(t) * inv_freq[k];
                float cs = std::cos(a), sn = std::sin(a);
                cos_t[t * hd + k] = cs; cos_t[t * hd + h2 + k] = cs;
                sin_t[t * hd + k] = sn; sin_t[t * hd + h2 + k] = sn;
            }
        }
        const float attn_scale = 1.0f / std::sqrt(static_cast<float>(hd));
        std::vector<float> y(T * D), qkv(T * 3 * D), q(nh * T * hd), k_buf(nh * T * hd), v(nh * T * hd), attn(T * D), proj(T * D);

        for (const auto& l : tf) {
            cancel.check();
            std::memcpy(y.data(), h.data(), T * D * sizeof(float));
            for (size_t t = 0; t < T; ++t) layer_norm_inplace(y.data() + t * D, D, eps, l.ln1_w.data(), l.ln1_b.data());
            matmul_f32(y.data(), T, D, l.qkv.data(), 3 * D, qkv.data(), threads);

            for (size_t t = 0; t < T; ++t) {
                const float* cs = cos_t.data() + t * hd;
                const float* sn = sin_t.data() + t * hd;
                for (size_t head = 0; head < nh; ++head) {
                    const float* qi = qkv.data() + t * 3 * D + head * hd;
                    const float* ki = qkv.data() + t * 3 * D + D + head * hd;
                    const float* vi = qkv.data() + t * 3 * D + 2 * D + head * hd;
                    float* qo = q.data() + (head * T + t) * hd;
                    float* ko = k_buf.data() + (head * T + t) * hd;
                    float* vo = v.data() + (head * T + t) * hd;
                    for (size_t j = 0; j < h2; ++j) {
                        qo[j] = qi[j] * cs[j] - qi[j + h2] * sn[j];
                        qo[j + h2] = qi[j + h2] * cs[j + h2] + qi[j] * sn[j + h2];
                        ko[j] = ki[j] * cs[j] - ki[j + h2] * sn[j];
                        ko[j + h2] = ki[j + h2] * cs[j + h2] + ki[j] * sn[j + h2];
                    }
                    std::memcpy(vo, vi, hd * sizeof(float));
                }
            }
            std::fill(attn.begin(), attn.end(), 0.0f);
            std::vector<float> scores(T);
            for (size_t head = 0; head < nh; ++head) {
                for (size_t t = 0; t < T; ++t) {
                    const size_t lo = (t >= window) ? (t - window + 1) : 0;
                    const float* qt = q.data() + (head * T + t) * hd;
                    float mx = -std::numeric_limits<float>::infinity();
                    for (size_t j = lo; j <= t; ++j) {
                        float sc = dot_f32(qt, k_buf.data() + (head * T + j) * hd, hd) * attn_scale;
                        scores[j] = sc;
                        if (sc > mx) mx = sc;
                    }
                    float sum = 0.0f;
                    for (size_t j = lo; j <= t; ++j) { scores[j] = std::exp(scores[j] - mx); sum += scores[j]; }
                    float inv_s = 1.0f / sum;
                    float* out = attn.data() + t * D + head * hd;
                    for (size_t j = lo; j <= t; ++j) {
                        float w = scores[j] * inv_s;
                        const float* vj = v.data() + (head * T + j) * hd;
                        for (size_t j2 = 0; j2 < hd; ++j2) out[j2] += w * vj[j2];
                    }
                }
            }
            matmul_f32(attn.data(), T, D, l.o.data(), D, proj.data(), threads);
            for (size_t idx = 0; idx < T * D; ++idx) h[idx] += proj[idx];

            std::memcpy(y.data(), h.data(), T * D * sizeof(float));
            for (size_t t = 0; t < T; ++t) layer_norm_inplace(y.data() + t * D, D, eps, l.ln2_w.data(), l.ln2_b.data());
            std::vector<float> f1(T * l.ff);
            matmul_f32(y.data(), T, D, l.fc1.data(), l.ff, f1.data(), threads);
            for (float& val : f1) val = gelu(val);
            matmul_f32(f1.data(), T, l.ff, l.fc2.data(), D, proj.data(), threads);
            for (size_t idx = 0; idx < T * D; ++idx) h[idx] += proj[idx];
        }
    }

    static void elu_inplace(std::vector<float>& x) {
        for (float& v : x) if (v < 0.0f) v = std::expm1(v);
    }

    std::vector<float> run_ops(std::vector<float> x, size_t& T, size_t from, size_t to, int threads, const CancelHook& cancel) {
        for (size_t i = from; i < to; ++i) {
            cancel.check();
            auto& op = ops[i];
            if (op.kind == SeanetOp::Elu) {
                elu_inplace(x);
            } else if (op.kind == SeanetOp::Conv) {
                x = op.c0.run(x.data(), T, nullptr, threads);
            } else if (op.kind == SeanetOp::ConvT) {
                x = op.ct.run(x.data(), T, threads);
                T *= op.ct.stride;
            } else {
                std::vector<float> branch = x;
                elu_inplace(branch);
                branch = op.c0.run(branch.data(), T, nullptr, threads);
                elu_inplace(branch);
                x = op.c1.run(branch.data(), T, x.data(), threads);
            }
        }
        return x;
    }

    std::vector<float> decode(const std::vector<float>& lat, size_t T, int threads, const CancelHook& cancel) {
        std::vector<float> h(T * D);
        matmul_f32(lat.data(), T, latent, inp_w.data(), D, h.data(), threads);
        for (size_t t = 0; t < T; ++t)
            for (size_t k = 0; k < D; ++k) h[t * D + k] += inp_b[k];
        run_transformer(h, T, threads, cancel);

        for (auto& op : ops) {
            if (op.kind == SeanetOp::Conv) op.c0.reset();
            else if (op.kind == SeanetOp::ConvT) op.ct.reset();
            else if (op.kind == SeanetOp::Res) { op.c0.reset(); op.c1.reset(); }
        }
        size_t curT = T;
        const size_t split_idx = std::min(split, ops.size());
        std::vector<float> mid = run_ops(std::move(h), curT, 0, split_idx, threads, cancel);
        const size_t mid_channels = mid.size() / curT;
        const size_t rows = std::max<size_t>(1, chunk * curT / T);

        std::vector<float> audio;
        for (size_t c = 0; c < curT; c += rows) {
            const size_t n = std::min(rows, curT - c);
            std::vector<float> slice(mid.begin() + c * mid_channels, mid.begin() + (c + n) * mid_channels);
            size_t subT = n;
            auto piece = run_ops(std::move(slice), subT, split_idx, ops.size(), threads, cancel);
            audio.insert(audio.end(), piece.begin(), piece.end());
        }
        return audio;
    }
};

struct WoofEngine {
    SpeechModel speech;
    DecoderModel decoder;
    std::vector<float> mean, std_dev;
    std::unordered_map<std::string, std::pair<std::vector<float>, size_t>> voices;
    size_t max_frames = 750;
    int threads = 4;
    TorchRandn rng{0};
    std::mutex mu;

    void load(const std::string& path, int num_threads) {
        threads = std::clamp(num_threads, 1, 6);
        auto npz = load_npz(path);
        auto it = npz.find("__tree__");
        if (it == npz.end()) throw std::runtime_error("Invalid Woof weights (missing __tree__).");
        Json st = JsonParser(npy_to_string(it->second)).parse();
        speech.init(npz, st.at("speech"));
        decoder.init(npz, st.at("decoder"));
        mean = npy_to_f32(lookup(npz, st.at("mean")));
        std_dev = npy_to_f32(lookup(npz, st.at("std")));
        max_frames = static_cast<size_t>(st.at("max_frames").as_int());
        for (const auto& kv_pair : st.at("voices").obj) {
            const auto& va = lookup(npz, kv_pair.second);
            voices.emplace(kv_pair.first, std::make_pair(npy_to_f32(va), va.shape[0]));
        }
    }
};

void throw_java(JNIEnv* env, const char* msg) {
    if (!env->ExceptionCheck()) {
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) env->ThrowNew(cls, msg);
    }
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_app_pocket_local_WoofNative_open(JNIEnv* env, jobject, jstring weightsPath, jint threads) {
    try {
        const char* utf = env->GetStringUTFChars(weightsPath, nullptr);
        if (!utf) throw std::runtime_error("Missing Woof weights path.");
        std::string path(utf);
        env->ReleaseStringUTFChars(weightsPath, utf);

        auto engine = std::make_unique<WoofEngine>();
        engine->load(path, threads);
        return reinterpret_cast<jlong>(engine.release());
    } catch (const std::exception& e) {
        throw_java(env, e.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_pocket_local_WoofNative_resetSeed(JNIEnv*, jobject, jlong handle, jint seed) {
    if (handle == 0) return;
    auto* engine = reinterpret_cast<WoofEngine*>(handle);
    std::lock_guard<std::mutex> lock(engine->mu);
    engine->rng.seed(static_cast<uint32_t>(seed));
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_app_pocket_local_WoofNative_synthesizePiece(JNIEnv* env, jobject, jlong handle, jstring voiceName,
                                                 jintArray textIds, jobject cancellation) {
    try {
        if (handle == 0) throw std::runtime_error("Woof engine is closed.");
        auto* engine = reinterpret_cast<WoofEngine*>(handle);
        std::lock_guard<std::mutex> lock(engine->mu);

        const char* v_utf = env->GetStringUTFChars(voiceName, nullptr);
        if (!v_utf) throw std::runtime_error("Missing voice name.");
        std::string voice(v_utf);
        env->ReleaseStringUTFChars(voiceName, v_utf);

        auto vit = engine->voices.find(voice);
        if (vit == engine->voices.end()) throw std::runtime_error("Unknown Woof voice: " + voice);

        const jsize id_len = env->GetArrayLength(textIds);
        std::vector<int> ids(id_len);
        env->GetIntArrayRegion(textIds, 0, id_len, reinterpret_cast<jint*>(ids.data()));

        CancelHook cancel{env, cancellation, nullptr};
        if (cancellation) {
            jclass cls = env->GetObjectClass(cancellation);
            cancel.method = env->GetMethodID(cls, "isCancelled", "()Z");
            env->DeleteLocalRef(cls);
        }

        auto lat = engine->speech.generate(vit->second.first, vit->second.second, ids,
                                           engine->max_frames, 0.5f, 0.9f, engine->rng, engine->threads, cancel);
        const size_t T = lat.size() / engine->speech.latent;
        if (T == 0) throw std::runtime_error("Woof generated zero audio frames.");
        for (size_t t = 0; t < T; ++t) {
            for (size_t k = 0; k < engine->speech.latent; ++k) {
                lat[t * engine->speech.latent + k] = lat[t * engine->speech.latent + k] * engine->std_dev[k] + engine->mean[k];
            }
        }
        auto audio = engine->decoder.decode(lat, T, engine->threads, cancel);
        cancel.check();

        jfloatArray out = env->NewFloatArray(static_cast<jsize>(audio.size()));
        if (!out) throw std::runtime_error("Could not allocate audio buffer.");
        env->SetFloatArrayRegion(out, 0, static_cast<jsize>(audio.size()), audio.data());
        return out;
    } catch (const std::exception& e) {
        if (std::string(e.what()) == "SPEECH_CANCELLED") {
            if (!env->ExceptionCheck()) {
                jclass cls = env->FindClass("java/util/concurrent/CancellationException");
                if (cls) env->ThrowNew(cls, "Speech cancelled.");
            }
        } else {
            throw_java(env, e.what());
        }
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_pocket_local_WoofNative_close(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<WoofEngine*>(handle);
}
