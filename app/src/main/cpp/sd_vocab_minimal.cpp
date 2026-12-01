#include "vocab.h"
#include "clip_merges.hpp"
#include "qwen_merges.hpp"
#include <stdexcept>

std::string load_clip_merges() {
    return std::string(reinterpret_cast<const char*>(clip_merges_utf8_c_str), sizeof(clip_merges_utf8_c_str));
}

std::string load_qwen2_merges() {
    return std::string(reinterpret_cast<const char*>(qwen2_merges_utf8_c_str), sizeof(qwen2_merges_utf8_c_str));
}

static std::string unsupported_tokenizer() {
    throw std::runtime_error("This image tokenizer is not bundled in RunLocal.");
}

std::string load_mistral_merges() { return unsupported_tokenizer(); }
std::string load_mistral_vocab_json() { return unsupported_tokenizer(); }
std::string load_t5_tokenizer_json() { return unsupported_tokenizer(); }
std::string load_umt5_tokenizer_json() { return unsupported_tokenizer(); }
std::string load_gemma_merges() { return unsupported_tokenizer(); }
std::string load_gemma_vocab_json() { return unsupported_tokenizer(); }
