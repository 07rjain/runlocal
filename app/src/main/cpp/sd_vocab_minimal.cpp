#include "vocab.h"
#include "sd_vocab_compressed.h"
#include <stdexcept>
#include <string>
#include <zlib.h>

namespace {

std::string inflate_table(const unsigned char* data, size_t comp_size, size_t raw_size) {
    std::string out(raw_size, '\0');
    uLongf dest_len = static_cast<uLongf>(raw_size);
    const int rc = uncompress(
        reinterpret_cast<Bytef*>(out.data()), &dest_len,
        reinterpret_cast<const Bytef*>(data), static_cast<uLong>(comp_size));
    if (rc != Z_OK || dest_len != raw_size) {
        throw std::runtime_error("Could not decompress bundled tokenizer table.");
    }
    return out;
}

std::string unsupported_tokenizer() {
    throw std::runtime_error("This image tokenizer is not bundled in RunLocal.");
}

} // namespace

std::string load_clip_merges() {
    return inflate_table(clip_merges_z, clip_merges_z_size, clip_merges_raw_size);
}

std::string load_qwen2_merges() {
    return inflate_table(qwen2_merges_z, qwen2_merges_z_size, qwen2_merges_raw_size);
}

std::string load_mistral_merges() { return unsupported_tokenizer(); }
std::string load_mistral_vocab_json() { return unsupported_tokenizer(); }
std::string load_t5_tokenizer_json() { return unsupported_tokenizer(); }
std::string load_umt5_tokenizer_json() { return unsupported_tokenizer(); }
std::string load_gemma_merges() { return unsupported_tokenizer(); }
std::string load_gemma_vocab_json() { return unsupported_tokenizer(); }
