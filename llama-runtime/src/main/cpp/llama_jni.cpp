#include <jni.h>
#include <llama.h>
#include <ggml-backend.h>
#include <ggml-cpu.h>
#include <algorithm>
#include <chrono>
#include <cstdint>
#include <fstream>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
using Clock = std::chrono::steady_clock;
constexpr int context_size = 2048;
constexpr int output_limit = 512;
constexpr int loyal_output_limit = 1024;

struct Session {
    std::unique_ptr<llama_model, decltype(&llama_model_free)> model{nullptr, llama_model_free};
    std::unique_ptr<llama_context, decltype(&llama_free)> context{nullptr, llama_free};
    std::unique_ptr<ggml_threadpool, decltype(&ggml_threadpool_free)> threadpool{nullptr, ggml_threadpool_free};
    std::vector<llama_token> cached_tokens;
    bool loyal_mode = false;

    ~Session() {
        if (context) llama_detach_threadpool(context.get());
        context.reset();
        threadpool.reset();
        model.reset();
    }
};

struct BigCoreTopology {
    int count = 0;
    bool cpumask[GGML_MAX_N_THREADS]{};
};

// Detect performance (prime + big) cores on big.LITTLE Android SoCs so GGML
// barrier-synchronized matmuls do not stall waiting on slow in-order LITTLE cores.
BigCoreTopology detect_big_cores() {
    BigCoreTopology topo;
    std::vector<std::pair<int, long long>> freqs;
    for (int cpu = 0; cpu < GGML_MAX_N_THREADS; ++cpu) {
        std::ifstream f("/sys/devices/system/cpu/cpu" + std::to_string(cpu) + "/cpufreq/cpuinfo_max_freq");
        long long khz = 0;
        if (f >> khz && khz > 0) freqs.emplace_back(cpu, khz);
    }
    if (freqs.size() < 4) return topo;
    long long min_khz = freqs.front().second;
    long long max_khz = freqs.front().second;
    for (const auto& [_, khz] : freqs) {
        min_khz = std::min(min_khz, khz);
        max_khz = std::max(max_khz, khz);
    }
    if (max_khz <= min_khz) return topo;
    std::vector<std::pair<int, long long>> big;
    for (const auto& entry : freqs) {
        if (entry.second > min_khz) big.push_back(entry);
    }
    if (big.size() < 2) return topo;
    // Prefer highest-clocked big/prime cores, capped at 6 to leave headroom for OS/UI.
    std::sort(big.begin(), big.end(), [](const auto& a, const auto& b) { return a.second > b.second; });
    const int limit = std::min<int>(static_cast<int>(big.size()), 6);
    for (int i = 0; i < limit; ++i) {
        topo.cpumask[big[i].first] = true;
    }
    topo.count = limit;
    return topo;
}

uint64_t read_total_ram_bytes() {
    std::ifstream f("/proc/meminfo");
    std::string key;
    uint64_t kb = 0;
    while (f >> key >> kb) {
        if (key == "MemTotal:") return kb * 1024ULL;
        std::string rest;
        std::getline(f, rest);
    }
    return 0;
}

void fail(JNIEnv* env, const char* message) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message);
}

std::string bytes(JNIEnv* env, jbyteArray value) {
    std::string result(env->GetArrayLength(value), '\0');
    env->GetByteArrayRegion(value, 0, static_cast<jsize>(result.size()), reinterpret_cast<jbyte*>(result.data()));
    if (env->ExceptionCheck()) throw std::runtime_error("Could not read the chat message.");
    return result;
}

std::string render_loyal(const std::vector<std::string>& contents) {
    std::string out;
    out.reserve(512);
    out += "<|im_start|>system\n";
    out += "Reasoning effort is set to low. Keep your thinking brief and focused, moving directly to the conclusion without unnecessary elaboration.";
    out += "<|im_end|>\n";
    for (size_t i = 0; i < contents.size(); ++i) {
        if (i % 2 == 0) {
            out += "<|im_start|>user\n";
            out += contents[i];
            out += "<|im_end|>\n";
        } else {
            out += "<|im_start|>assistant\n<think>\n\n</think>\n\n";
            out += contents[i];
            out += "<|im_end|>\n";
        }
    }
    out += "<|im_start|>assistant\n<think>\n";
    return out;
}

std::string render(const llama_model* model, const std::vector<std::string>& contents, bool loyal_mode) {
    if (loyal_mode) return render_loyal(contents);
    std::vector<llama_chat_message> messages;
    messages.reserve(contents.size());
    for (size_t i = 0; i < contents.size(); ++i)
        messages.push_back({ i % 2 == 0 ? "user" : "assistant", contents[i].c_str() });
    const auto* tmpl = llama_model_chat_template(model, nullptr);
    if (!tmpl) throw std::runtime_error("Choose an instruct GGUF with a built-in chat template.");
    const int length = llama_chat_apply_template(tmpl, messages.data(), messages.size(), true, nullptr, 0);
    if (length <= 0 || length > 65536) throw std::runtime_error("This GGUF chat template is unsupported or the prompt is too long.");
    std::string result(length + 1, '\0');
    if (llama_chat_apply_template(tmpl, messages.data(), messages.size(), true, result.data(), result.size()) != length)
        throw std::runtime_error("Could not render this GGUF chat template.");
    result.resize(length);
    return result;
}

// Find the longest valid UTF-8 prefix so incomplete multi-byte sequences stay buffered until complete.
size_t valid_utf8_prefix(const std::string& s) {
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        const auto c = static_cast<unsigned char>(s[i]);
        size_t need = 1;
        if ((c & 0x80) == 0) need = 1;
        else if ((c & 0xE0) == 0xC0) need = 2;
        else if ((c & 0xF0) == 0xE0) need = 3;
        else if ((c & 0xF8) == 0xF0) need = 4;
        else { ++i; continue; }
        if (i + need > n) break;
        i += need;
    }
    return i;
}

void stream_delta(JNIEnv* env, jobject listener, jmethodID update, const char* data, size_t len) {
    if (len == 0) return;
    auto buffer = env->NewByteArray(static_cast<jsize>(len));
    if (!buffer) throw std::runtime_error("Could not allocate a chat response.");
    env->SetByteArrayRegion(buffer, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte*>(data));
    if (!env->ExceptionCheck()) env->CallVoidMethod(listener, update, buffer);
    env->DeleteLocalRef(buffer);
    if (env->ExceptionCheck()) throw std::runtime_error("Could not deliver a chat response.");
}

bool has_gpu_device() {
    if (!llama_supports_gpu_offload()) return false;
    return ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_GPU) != nullptr ||
           ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_IGPU) != nullptr;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_app_pocket_local_LlamaNative_open(JNIEnv* env, jobject, jbyteArray path, jboolean useGpu, jint threads, jboolean loyalMode) {
    try {
        const auto filename = bytes(env, path);
        static const bool initialized = [] { llama_backend_init(); return true; }();
        (void) initialized;
        const bool loyal = loyalMode == JNI_TRUE;
        if (useGpu && !has_gpu_device()) {
            throw std::runtime_error("Vulkan GPU processing is unavailable on this phone for llama.cpp. Choose CPU only and retry.");
        }
        auto session = std::make_unique<Session>();
        session->loyal_mode = loyal;
        auto model_params = llama_model_default_params();
        if (useGpu) {
            if (loyal) {
                const uint64_t total_ram = read_total_ram_bytes();
                // On 10+ GiB phones (e.g. 12-16 GB RAM), offload all 64 layers to Vulkan GPU;
                // on 8 GB phones, offload a safe subset so unified memory does not OOM.
                model_params.n_gpu_layers = (total_ram == 0 || total_ram >= 10ULL * 1024 * 1024 * 1024) ? -1 : 28;
            } else {
                model_params.n_gpu_layers = -1;
            }
        } else {
            model_params.n_gpu_layers = 0;
        }
        if (loyal) {
            // Stream 6.16 GB of ternary weights directly via zero-copy mmap without repacking into anonymous RAM.
            model_params.load_mode = LLAMA_LOAD_MODE_MMAP;
            model_params.use_extra_bufts = false;
        }
        session->model.reset(llama_model_load_from_file(filename.c_str(), model_params));
        if (!session->model) {
            throw std::runtime_error(useGpu
                ? "Could not load this GGUF model on the Vulkan GPU. Choose CPU only and retry."
                : "Could not load this chat GGUF with llama.cpp.");
        }
        const auto big = detect_big_cores();
        const int n_threads = big.count > 0 ? big.count : std::clamp(static_cast<int>(threads), 1, 8);
        auto context_params = llama_context_default_params();
        context_params.n_ctx = context_size;
        context_params.n_batch = loyal ? 256 : 512;
        context_params.n_ubatch = loyal ? 256 : 512;
        context_params.n_threads = n_threads;
        context_params.n_threads_batch = n_threads;
        context_params.flash_attn_type = loyal ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_AUTO;
        if (loyal) {
            context_params.type_k = GGML_TYPE_Q8_0;
            context_params.type_v = GGML_TYPE_Q8_0;
        }
        context_params.no_perf = false;
        session->context.reset(llama_init_from_model(session->model.get(), context_params));
        if (!session->context) {
            throw std::runtime_error(useGpu
                ? "Could not allocate the Vulkan GPU context for this GGUF model. Choose CPU only or a smaller model."
                : "Could not allocate the GGUF chat context.");
        }
        if (big.count > 0) {
            auto tp_params = ggml_threadpool_params_default(big.count);
            std::copy(std::begin(big.cpumask), std::end(big.cpumask), std::begin(tp_params.cpumask));
            tp_params.strict_cpu = true;
            tp_params.prio = GGML_SCHED_PRIO_MEDIUM;
            tp_params.poll = 50;
            session->threadpool.reset(ggml_threadpool_new(&tp_params));
            if (session->threadpool) {
                llama_attach_threadpool(session->context.get(), session->threadpool.get(), session->threadpool.get());
            }
        }
        return reinterpret_cast<jlong>(session.release());
    } catch (const std::exception& error) {
        fail(env, error.what());
        return 0;
    }
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_app_pocket_local_LlamaNative_generate(JNIEnv* env, jobject, jlong handle, jobjectArray history, jobject listener) {
    try {
        auto& session = *reinterpret_cast<Session*>(handle);
        auto* ctx = session.context.get();
        const auto* vocab = llama_model_get_vocab(session.model.get());
        const auto start = Clock::now();
        const int msg_count = env->GetArrayLength(history);
        std::vector<std::string> messages;
        messages.reserve(msg_count);
        for (int i = 0; i < msg_count; ++i) {
            auto value = static_cast<jbyteArray>(env->GetObjectArrayElement(history, i));
            messages.push_back(bytes(env, value));
            env->DeleteLocalRef(value);
        }
        const auto prompt = render(session.model.get(), messages, session.loyal_mode);
        std::vector<llama_token> tokens(context_size);
        const int count = llama_tokenize(vocab, prompt.data(), prompt.size(), tokens.data(), tokens.size(), true, true);
        if (count <= 0 || count >= context_size - 1) throw std::runtime_error("The prompt exceeds the GGUF chat context length.");
        tokens.resize(count);

        auto klass = env->GetObjectClass(listener);
        auto update = env->GetMethodID(klass, "onText", "([B)V");
        env->DeleteLocalRef(klass);
        if (!update) return nullptr;

        // Reuse the matching KV-cache prefix across turns instead of re-prefilling the entire history.
        size_t n_past = 0;
        const size_t shared_limit = std::min(session.cached_tokens.size(), tokens.size() - 1);
        while (n_past < shared_limit && session.cached_tokens[n_past] == tokens[n_past]) ++n_past;

        auto* mem = llama_get_memory(ctx);
        if (n_past == 0) {
            llama_memory_clear(mem, true);
        } else if (n_past < session.cached_tokens.size()) {
            if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(n_past), -1)) {
                llama_memory_clear(mem, true);
                n_past = 0;
            }
        }
        session.cached_tokens.resize(n_past);

        llama_perf_context_reset(ctx);
        // Decode remaining prompt tokens in chunks up to n_batch.
        const int n_batch = static_cast<int>(llama_n_batch(ctx));
        for (int offset = static_cast<int>(n_past); offset < count; offset += n_batch) {
            const int chunk = std::min(n_batch, count - offset);
            if (llama_decode(ctx, llama_batch_get_one(tokens.data() + offset, chunk)) != 0) {
                session.cached_tokens.clear();
                throw std::runtime_error("llama.cpp could not evaluate the prompt.");
            }
        }
        session.cached_tokens.insert(session.cached_tokens.end(), tokens.begin() + static_cast<ptrdiff_t>(n_past), tokens.end());

        std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> sampler(nullptr, llama_sampler_free);
        if (session.loyal_mode) {
            auto sparams = llama_sampler_chain_default_params();
            auto* chain = llama_sampler_chain_init(sparams);
            if (!chain) throw std::runtime_error("Could not initialize the Loyal GGUF sampler.");
            llama_sampler_chain_add(chain, llama_sampler_init_top_k(20));
            llama_sampler_chain_add(chain, llama_sampler_init_top_p(0.95f, 1));
            llama_sampler_chain_add(chain, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 256, 1.0f, 0.0f, 1.5f));
            llama_sampler_chain_add(chain, llama_sampler_init_temp(1.0f));
            llama_sampler_chain_add(chain, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
            sampler.reset(chain);
        } else {
            sampler.reset(llama_sampler_init_greedy());
            if (!sampler) throw std::runtime_error("Could not initialize the GGUF sampler.");
        }

        double first_token_ms = -1;
        int generated = 0;
        std::string pending_utf8;
        const int max_output = session.loyal_mode ? loyal_output_limit : output_limit;
        const int limit = std::min(max_output, context_size - count - 1);
        for (int i = 0; i < limit; ++i) {
            auto token = llama_sampler_sample(sampler.get(), ctx, -1);
            if (llama_vocab_is_eog(vocab, token)) break;
            if (generated++ == 0) first_token_ms = std::chrono::duration<double, std::milli>(Clock::now() - start).count();
            char piece[1024];
            const int length = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, session.loyal_mode);
            if (length < 0) throw std::runtime_error("An unusually large token exceeded the output buffer.");
            if (length > 0) {
                pending_utf8.append(piece, length);
                const size_t ready = valid_utf8_prefix(pending_utf8);
                if (ready > 0) {
                    stream_delta(env, listener, update, pending_utf8.data(), ready);
                    pending_utf8.erase(0, ready);
                }
            }
            if (i + 1 < limit) {
                if (llama_decode(ctx, llama_batch_get_one(&token, 1)) != 0) {
                    session.cached_tokens.clear();
                    throw std::runtime_error("llama.cpp could not continue decoding.");
                }
                session.cached_tokens.push_back(token);
            }
        }
        if (!pending_utf8.empty()) stream_delta(env, listener, update, pending_utf8.data(), pending_utf8.size());

        auto performance = llama_perf_context(ctx);
        const double rate = performance.n_eval > 0 && performance.t_eval_ms > 0
            ? performance.n_eval * 1000.0 / performance.t_eval_ms : 0;
        const jdouble metrics[]{ static_cast<double>(generated), rate, first_token_ms / 1000 };
        auto output = env->NewDoubleArray(3);
        if (output) env->SetDoubleArrayRegion(output, 0, 3, metrics);
        return output;
    } catch (const std::exception& error) {
        fail(env, error.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_pocket_local_LlamaNative_close(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Session*>(handle);
}
