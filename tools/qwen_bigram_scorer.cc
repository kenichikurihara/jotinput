#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <string>
#include <thread>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

#include "llama.h"

namespace {

constexpr uint32_t CKPT_MAGIC = 0x4A504247u; // "JPBG"
constexpr uint32_t CKPT_VERSION = 1u;

void QuietLogCallback(ggml_log_level level, const char * text, void * /*user_data*/) {
    if (level >= GGML_LOG_LEVEL_ERROR) {
        std::fputs(text, stderr);
    }
}

uint64_t PackEdge(llama_token u, llama_token v) {
    return (static_cast<uint64_t>(static_cast<uint32_t>(u)) << 32) |
           static_cast<uint32_t>(v);
}

std::pair<llama_token, llama_token> UnpackEdge(uint64_t packed) {
    llama_token u = static_cast<llama_token>(static_cast<int32_t>(packed >> 32));
    llama_token v = static_cast<llama_token>(static_cast<int32_t>(packed & 0xFFFFFFFFu));
    return {u, v};
}

std::vector<llama_token> Tokenize(const llama_vocab * vocab, const std::string & text, bool add_special) {
    std::vector<llama_token> toks(std::max<size_t>(16, text.size() + 8));
    int32_t n = llama_tokenize(
        vocab, text.c_str(), static_cast<int32_t>(text.size()),
        toks.data(), static_cast<int32_t>(toks.size()), add_special, false);
    if (n < 0) {
        toks.resize(static_cast<size_t>(-n));
        n = llama_tokenize(
            vocab, text.c_str(), static_cast<int32_t>(text.size()),
            toks.data(), static_cast<int32_t>(toks.size()), add_special, false);
    }
    if (n <= 0) return {};
    toks.resize(static_cast<size_t>(n));
    return toks;
}

void BatchAddToken(
    llama_batch & batch, llama_token tok, llama_pos pos, llama_seq_id seq_id, bool need_logits
) {
    int i = batch.n_tokens++;
    batch.token[i] = tok;
    batch.pos[i] = pos;
    batch.n_seq_id[i] = 1;
    batch.seq_id[i][0] = seq_id;
    batch.logits[i] = need_logits ? 1 : 0;
}

void ComputeLogSoftmax(const float * logits, int n_vocab, std::vector<float> & out_lp) {
    out_lp.resize(n_vocab);
    float max_v = logits[0];
    for (int i = 1; i < n_vocab; ++i) {
        if (logits[i] > max_v) max_v = logits[i];
    }
    double sum_exp = 0.0;
    for (int i = 0; i < n_vocab; ++i) {
        double e = std::exp(static_cast<double>(logits[i] - max_v));
        out_lp[i] = static_cast<float>(logits[i] - max_v);
        sum_exp += e;
    }
    float log_sum = static_cast<float>(std::log(sum_exp));
    for (int i = 0; i < n_vocab; ++i) {
        out_lp[i] -= log_sum;
    }
}

float ComputeSingleLogProb(const float * logits, int n_vocab, llama_token target) {
    float max_v = logits[0];
    for (int i = 1; i < n_vocab; ++i) {
        if (logits[i] > max_v) max_v = logits[i];
    }
    double sum_exp = 0.0;
    for (int i = 0; i < n_vocab; ++i) {
        sum_exp += std::exp(static_cast<double>(logits[i] - max_v));
    }
    return static_cast<float>(static_cast<double>(logits[target] - max_v) - std::log(sum_exp));
}

bool LoadCheckpoint(
    const std::string & path,
    std::unordered_set<llama_token> & done_u,
    std::unordered_map<uint64_t, float> & pair_lp
) {
    if (path.empty()) return false;
    std::ifstream in(path, std::ios::binary);
    if (!in) return false;
    uint32_t magic = 0, version = 0, n_done = 0;
    in.read(reinterpret_cast<char *>(&magic), sizeof(magic));
    in.read(reinterpret_cast<char *>(&version), sizeof(version));
    in.read(reinterpret_cast<char *>(&n_done), sizeof(n_done));
    if (!in || magic != CKPT_MAGIC || version != CKPT_VERSION) return false;

    for (uint32_t i = 0; i < n_done; ++i) {
        int32_t u = 0;
        uint32_t cnt = 0;
        in.read(reinterpret_cast<char *>(&u), sizeof(u));
        in.read(reinterpret_cast<char *>(&cnt), sizeof(cnt));
        if (!in) return false;
        for (uint32_t j = 0; j < cnt; ++j) {
            int32_t v = 0;
            float lp = 0.0f;
            in.read(reinterpret_cast<char *>(&v), sizeof(v));
            in.read(reinterpret_cast<char *>(&lp), sizeof(lp));
            if (!in) return false;
            pair_lp[PackEdge(static_cast<llama_token>(u), static_cast<llama_token>(v))] = lp;
        }
        done_u.insert(static_cast<llama_token>(u));
    }
    return true;
}

void SaveCheckpoint(
    const std::string & path,
    const std::unordered_set<llama_token> & done_u,
    const std::unordered_map<uint64_t, float> & pair_lp
) {
    if (path.empty()) return;

    // Persist ALL completed edges in `pair_lp` grouped by `u`, not just edges from the
    // current run's `needed_next`, so differential runs never drop previously cached edges.
    std::unordered_map<llama_token, std::vector<std::pair<llama_token, float>>> grouped;
    grouped.reserve(done_u.size() + 64);
    for (const auto & kv : pair_lp) {
        auto edge = UnpackEdge(kv.first);
        if (done_u.find(edge.first) != done_u.end()) {
            grouped[edge.first].emplace_back(edge.second, kv.second);
        }
    }

    std::vector<llama_token> sorted_u;
    sorted_u.reserve(grouped.size());
    for (const auto & kv : grouped) {
        sorted_u.push_back(kv.first);
    }
    std::sort(sorted_u.begin(), sorted_u.end());

    std::string tmp = path + ".tmp";
    {
        std::ofstream out(tmp, std::ios::binary | std::ios::trunc);
        if (!out) {
            std::cerr << "WARNING: Failed to open checkpoint tmp: " << tmp << "\n";
            return;
        }
        uint32_t magic = CKPT_MAGIC;
        uint32_t version = CKPT_VERSION;
        uint32_t n_done = static_cast<uint32_t>(sorted_u.size());
        out.write(reinterpret_cast<const char *>(&magic), sizeof(magic));
        out.write(reinterpret_cast<const char *>(&version), sizeof(version));
        out.write(reinterpret_cast<const char *>(&n_done), sizeof(n_done));
        for (llama_token u : sorted_u) {
            auto & vs = grouped[u];
            std::sort(vs.begin(), vs.end(), [](const auto & a, const auto & b) {
                return a.first < b.first;
            });
            int32_t ui = static_cast<int32_t>(u);
            uint32_t cnt = static_cast<uint32_t>(vs.size());
            out.write(reinterpret_cast<const char *>(&ui), sizeof(ui));
            out.write(reinterpret_cast<const char *>(&cnt), sizeof(cnt));
            for (const auto & vp : vs) {
                int32_t vi = static_cast<int32_t>(vp.first);
                float lp = vp.second;
                out.write(reinterpret_cast<const char *>(&vi), sizeof(vi));
                out.write(reinterpret_cast<const char *>(&lp), sizeof(lp));
            }
        }
        out.flush();
        if (!out) {
            std::cerr << "WARNING: Failed while flushing checkpoint tmp: " << tmp << "\n";
            return;
        }
    }
    std::rename(tmp.c_str(), path.c_str());
}

struct DictJob {
    std::string id;
    std::string input_txt;
    std::string output_tsv;
};

DictJob ParseDictArg(const std::string & spec) {
    size_t c1 = spec.find(':');
    size_t c2 = spec.rfind(':');
    if (c1 == std::string::npos || c2 == std::string::npos || c1 == c2) {
        std::cerr << "Invalid --dict format (expected <id>:<uniq_txt>:<out_tsv>): " << spec << "\n";
        std::exit(1);
    }
    return {spec.substr(0, c1), spec.substr(c1 + 1, c2 - c1 - 1), spec.substr(c2 + 1)};
}

} // namespace

int main(int argc, char ** argv) {
    llama_log_set(QuietLogCallback, nullptr);
    llama_backend_init();

    std::string model_path = "tools/models/Qwen3.5-2B-Q4_K_M.gguf";
    std::string prefix = "\xE3\x81\x93\xE3\x82\x8C\xE3\x81\xAF"; // "これは"
    std::string label = "CHANNEL";
    std::string checkpoint_path;
    int batch_seqs = 32;
    int n_threads = std::max(2, std::min(4, static_cast<int>(std::thread::hardware_concurrency())));
    size_t max_new_u = 0;
    std::vector<DictJob> jobs;

    for (int i = 1; i < argc; ++i) {
        std::string a = argv[i];
        if (a == "--model" && i + 1 < argc) model_path = argv[++i];
        else if (a == "--prefix" && i + 1 < argc) prefix = argv[++i];
        else if (a == "--label" && i + 1 < argc) label = argv[++i];
        else if (a == "--checkpoint" && i + 1 < argc) checkpoint_path = argv[++i];
        else if (a == "--batch-seqs" && i + 1 < argc) batch_seqs = std::max(1, std::stoi(argv[++i]));
        else if (a == "--threads" && i + 1 < argc) n_threads = std::max(1, std::stoi(argv[++i]));
        else if (a == "--max-new-u" && i + 1 < argc) max_new_u = static_cast<size_t>(std::stoull(argv[++i]));
        else if (a == "--dict" && i + 1 < argc) jobs.push_back(ParseDictArg(argv[++i]));
        else {
            std::cerr << "Unknown or incomplete argument: " << a << "\n";
            return 1;
        }
    }
    if (jobs.empty()) {
        std::cerr << "At least one --dict <id>:<uniq_txt>:<out_tsv> is required.\n";
        return 1;
    }

    llama_model_params mparams = llama_model_default_params();
    llama_model * model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (!model) {
        std::cerr << "Failed to load model: " << model_path << "\n";
        llama_backend_free();
        return 1;
    }
    const llama_vocab * vocab = llama_model_get_vocab(model);
    const int n_vocab = llama_vocab_n_tokens(vocab);

    // Pass 1: streaming scan over all --dict inputs without storing surface strings in RAM
    std::unordered_map<llama_token, std::vector<llama_token>> needed_next;
    needed_next.reserve(40000);
    size_t total_surfaces = 0;
    size_t total_multi = 0;
    for (const auto & job : jobs) {
        std::ifstream in(job.input_txt);
        if (!in) {
            std::cerr << "Failed to open input: " << job.input_txt << "\n";
            llama_model_free(model);
            llama_backend_free();
            return 1;
        }
        std::string line;
        size_t j_surf = 0;
        while (std::getline(in, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            if (line.empty()) continue;
            auto toks = Tokenize(vocab, line, false);
            if (toks.empty()) continue;
            j_surf++;
            total_surfaces++;
            if (toks.size() > 1) {
                total_multi++;
                for (size_t j = 0; j + 1 < toks.size(); ++j) {
                    needed_next[toks[j]].push_back(toks[j + 1]);
                }
            }
        }
        std::cerr << "[" << label << "] scanned " << job.id << ": " << j_surf << " surfaces\n";
    }

    // Handle zero-surface input files cleanly without allocating a llama_context
    if (total_surfaces == 0) {
        for (const auto & job : jobs) {
            std::string tmp_out = job.output_tsv + ".tmp";
            {
                std::ofstream out(tmp_out, std::ios::trunc);
                if (!out) {
                    std::cerr << "Failed to open output: " << tmp_out << "\n";
                    llama_model_free(model);
                    llama_backend_free();
                    return 1;
                }
                out.flush();
                if (!out) {
                    std::cerr << "Write error on " << tmp_out << "\n";
                    llama_model_free(model);
                    llama_backend_free();
                    return 1;
                }
            }
            if (std::rename(tmp_out.c_str(), job.output_tsv.c_str()) != 0) {
                std::cerr << "Rename error to " << job.output_tsv << "\n";
                llama_model_free(model);
                llama_backend_free();
                return 1;
            }
            std::cout << "[" << label << "] wrote 0 scores -> " << job.output_tsv << "\n";
        }
        llama_model_free(model);
        llama_backend_free();
        return 0;
    }

    std::vector<llama_token> unique_u;
    unique_u.reserve(needed_next.size());
    size_t total_edges = 0;
    for (auto & kv : needed_next) {
        auto & vec = kv.second;
        std::sort(vec.begin(), vec.end());
        vec.erase(std::unique(vec.begin(), vec.end()), vec.end());
        total_edges += vec.size();
        unique_u.push_back(kv.first);
    }
    std::sort(unique_u.begin(), unique_u.end());

    std::unordered_set<llama_token> done_u;
    std::unordered_map<uint64_t, float> pair_lp;
    pair_lp.reserve(total_edges + 1024);
    if (LoadCheckpoint(checkpoint_path, done_u, pair_lp)) {
        std::cerr << "[" << label << "] loaded checkpoint: " << done_u.size()
                  << " u tokens, " << pair_lp.size() << " edges\n";
    }

    // Per-edge verification: re-queue any `u` whose `needed_next[u]` contains a successor `v`
    // missing from `pair_lp` so incremental diff batches never fail on unseen transitions.
    std::vector<llama_token> pending_u;
    pending_u.reserve(unique_u.size());
    std::unordered_map<llama_token, llama_token> probe_v_for_u;
    for (llama_token u : unique_u) {
        bool has_missing_edge = false;
        for (llama_token v : needed_next[u]) {
            if (pair_lp.find(PackEdge(u, v)) == pair_lp.end()) {
                has_missing_edge = true;
                if (probe_v_for_u.find(u) == probe_v_for_u.end()) {
                    probe_v_for_u[u] = v;
                }
            }
        }
        if (has_missing_edge) {
            pending_u.push_back(u);
        }
    }
    bool stopped_early_for_chunk = false;
    size_t total_remaining = pending_u.size();
    if (max_new_u > 0 && pending_u.size() > max_new_u) {
        pending_u.resize(max_new_u);
        stopped_early_for_chunk = true;
    }

    std::cerr << "[" << label << "] Pass 1 summary: surfaces=" << total_surfaces
              << " multi=" << total_multi
              << " uniq_u=" << unique_u.size()
              << " pending_u=" << pending_u.size() << "/" << total_remaining
              << " unique_edges=" << total_edges
              << " threads=" << n_threads << "\n";

    // Init llama context
    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = 2048;
    cparams.n_batch = 512;
    cparams.n_ubatch = 512;
    cparams.n_seq_max = static_cast<uint32_t>(std::max(2, batch_seqs + 1));
    cparams.n_outputs_max = 512;
    cparams.n_threads = static_cast<int32_t>(n_threads);
    cparams.n_threads_batch = static_cast<int32_t>(n_threads);
    cparams.no_perf = true;
    llama_context * ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        std::cerr << "Failed to init llama_context\n";
        llama_model_free(model);
        llama_backend_free();
        return 1;
    }

    auto prefix_toks = Tokenize(vocab, prefix, true);
    int prefix_len = static_cast<int>(prefix_toks.size());
    if (prefix_len <= 0) {
        std::cerr << "Prefix tokenized to empty sequence.\n";
        llama_free(ctx);
        llama_model_free(model);
        llama_backend_free();
        return 1;
    }
    llama_memory_t mem = llama_get_memory(ctx);

    // Always compute exact prefix_lp for prefix `"これは"`
    llama_memory_clear(mem, true);
    llama_batch pbatch = llama_batch_init(static_cast<int32_t>(std::max(32, prefix_len + 4)), 0, 1);
    for (int j = 0; j < prefix_len; ++j) {
        BatchAddToken(pbatch, prefix_toks[j], j, 0, j + 1 == prefix_len);
    }
    if (llama_decode(ctx, pbatch) != 0) {
        std::cerr << "Prefix decode failed\n";
        llama_batch_free(pbatch);
        llama_free(ctx);
        llama_model_free(model);
        llama_backend_free();
        return 1;
    }
    std::vector<float> prefix_lp;
    ComputeLogSoftmax(llama_get_logits_ith(ctx, prefix_len - 1), n_vocab, prefix_lp);
    llama_batch_free(pbatch);

    if (!pending_u.empty()) {
        // Probe seq_cp bit parity before running batched scoring (fail closed on mismatch)
        llama_token test_u = pending_u[0];
        llama_token test_v = (probe_v_for_u.find(test_u) != probe_v_for_u.end())
            ? probe_v_for_u[test_u]
            : needed_next[test_u][0];
        llama_memory_clear(mem, false);
        llama_batch probe = llama_batch_init(static_cast<int32_t>(std::max(32, prefix_len + 4)), 0, 1);
        for (int j = 0; j < prefix_len; ++j) {
            BatchAddToken(probe, prefix_toks[j], j, 0, false);
        }
        BatchAddToken(probe, test_u, prefix_len, 0, true);
        if (llama_decode(ctx, probe) != 0) {
            std::cerr << "Direct probe failed\n";
            llama_batch_free(probe);
            llama_free(ctx);
            llama_model_free(model);
            llama_backend_free();
            return 2;
        }
        float lp_dir = ComputeSingleLogProb(llama_get_logits_ith(ctx, prefix_len), n_vocab, test_v);

        llama_memory_clear(mem, false);
        probe.n_tokens = 0;
        for (int j = 0; j < prefix_len; ++j) {
            BatchAddToken(probe, prefix_toks[j], j, 0, false);
        }
        if (llama_decode(ctx, probe) != 0) {
            std::cerr << "Prefix probe failed\n";
            llama_batch_free(probe);
            llama_free(ctx);
            llama_model_free(model);
            llama_backend_free();
            return 2;
        }
        llama_memory_seq_cp(mem, 0, 1, -1, -1);
        probe.n_tokens = 0;
        BatchAddToken(probe, test_u, prefix_len, 1, true);
        if (llama_decode(ctx, probe) != 0) {
            std::cerr << "seq_cp probe failed\n";
            llama_batch_free(probe);
            llama_free(ctx);
            llama_model_free(model);
            llama_backend_free();
            return 2;
        }
        float lp_cp = ComputeSingleLogProb(llama_get_logits_ith(ctx, 0), n_vocab, test_v);
        llama_batch_free(probe);

        double diff = std::fabs(static_cast<double>(lp_dir) - static_cast<double>(lp_cp));
        std::cerr << "[" << label << "] seq_cp parity check: direct=" << lp_dir
                  << " seq_cp=" << lp_cp << " diff=" << diff << "\n";
        if (diff >= 1e-2) {
            std::cerr << "ABORT: seq_cp parity diff exceeded 1e-2!\n";
            llama_free(ctx);
            llama_model_free(model);
            llama_backend_free();
            return 2;
        }

        // Re-seed prefix on seq 0 cleanly
        llama_memory_clear(mem, false);
        llama_batch init_p = llama_batch_init(static_cast<int32_t>(std::max(32, prefix_len + 4)), 0, 1);
        for (int j = 0; j < prefix_len; ++j) {
            BatchAddToken(init_p, prefix_toks[j], j, 0, false);
        }
        if (llama_decode(ctx, init_p) != 0) {
            std::cerr << "Prefix re-seed failed\n";
            llama_batch_free(init_p);
            llama_free(ctx);
            llama_model_free(model);
            llama_backend_free();
            return 1;
        }
        llama_batch_free(init_p);

        auto t_score0 = std::chrono::steady_clock::now();
        int max_seqs = std::min(batch_seqs, 512);
        llama_batch batch = llama_batch_init(512, 0, 1);
        std::vector<float> tmp_lp;
        size_t last_log_at = 0;
        size_t last_ckpt_at = 0;
        size_t idx = 0;

        while (idx < pending_u.size()) {
            batch.n_tokens = 0;
            int count = std::min<int>(max_seqs, static_cast<int>(pending_u.size() - idx));
            for (int s = 0; s < count; ++s) {
                llama_seq_id sid = s + 1;
                llama_memory_seq_rm(mem, sid, -1, -1);
                llama_memory_seq_cp(mem, 0, sid, -1, -1);
                BatchAddToken(batch, pending_u[idx + s], prefix_len, sid, true);
            }
            if (llama_decode(ctx, batch) != 0) {
                std::cerr << "Batch decode failed at idx=" << idx << "\n";
                llama_batch_free(batch);
                llama_free(ctx);
                llama_model_free(model);
                llama_backend_free();
                return 1;
            }
            for (int s = 0; s < count; ++s) {
                llama_token u = pending_u[idx + s];
                ComputeLogSoftmax(llama_get_logits_ith(ctx, s), n_vocab, tmp_lp);
                for (llama_token v : needed_next[u]) {
                    pair_lp[PackEdge(u, v)] = tmp_lp[v];
                }
                done_u.insert(u);
            }
            idx += static_cast<size_t>(count);

            if (idx - last_log_at >= 1000 || idx == pending_u.size()) {
                last_log_at = idx;
                double elapsed = std::chrono::duration<double>(
                    std::chrono::steady_clock::now() - t_score0).count();
                double rate = elapsed > 0.0 ? static_cast<double>(idx) / elapsed : 0.0;
                double eta_min = rate > 0.0 ? (static_cast<double>(pending_u.size() - idx) / rate / 60.0) : 0.0;
                double pct = 100.0 * static_cast<double>(idx) / static_cast<double>(pending_u.size());
                std::fprintf(
                    stderr,
                    "[%s] progress: %zu/%zu (%.1f%%) elapsed=%.1fs rate=%.2f u/s eta=%.1fm\n",
                    label.c_str(), idx, pending_u.size(), pct, elapsed, rate, eta_min);
                std::fflush(stderr);
            }
            if (idx - last_ckpt_at >= 1024) {
                last_ckpt_at = idx;
                SaveCheckpoint(checkpoint_path, done_u, pair_lp);
            }
        }
        llama_batch_free(batch);
        SaveCheckpoint(checkpoint_path, done_u, pair_lp);
    }

    // Free heavy KV/recurrent state context before Pass 2 streaming output
    llama_free(ctx);
    ctx = nullptr;
    if (stopped_early_for_chunk) {
        std::cerr << "[" << label << "] chunk complete: " << done_u.size()
                  << "/" << unique_u.size() << " unique_u checkpointed (exit 10)\n";
        llama_model_free(model);
        llama_backend_free();
        return 10;
    }

    // Pass 2: streaming atomic TSV output per dictionary
    for (const auto & job : jobs) {
        std::ifstream in(job.input_txt);
        if (!in) {
            std::cerr << "Failed to re-open input: " << job.input_txt << "\n";
            llama_model_free(model);
            llama_backend_free();
            return 1;
        }
        std::string tmp_out = job.output_tsv + ".tmp";
        std::ofstream out(tmp_out, std::ios::trunc);
        if (!out) {
            std::cerr << "Failed to open output: " << tmp_out << "\n";
            llama_model_free(model);
            llama_backend_free();
            return 1;
        }
        out << std::fixed << std::setprecision(6);
        std::string line;
        size_t written = 0;
        while (std::getline(in, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            if (line.empty()) continue;
            auto toks = Tokenize(vocab, line, false);
            if (toks.empty()) continue;
            double nll = std::max(0.0, static_cast<double>(-prefix_lp[toks[0]]));
            for (size_t j = 0; j + 1 < toks.size(); ++j) {
                nll += std::max(0.0, static_cast<double>(-pair_lp.at(PackEdge(toks[j], toks[j + 1]))));
            }
            out << line << "\t" << nll << "\t" << toks.size() << "\n";
            written++;
        }
        out.flush();
        if (!out) {
            std::cerr << "Write error on " << tmp_out << "\n";
            llama_model_free(model);
            llama_backend_free();
            return 1;
        }
        out.close();
        if (std::rename(tmp_out.c_str(), job.output_tsv.c_str()) != 0) {
            std::cerr << "Rename error to " << job.output_tsv << "\n";
            llama_model_free(model);
            llama_backend_free();
            return 1;
        }
        std::cout << "[" << label << "] wrote " << written << " scores -> " << job.output_tsv << "\n";
    }

    llama_model_free(model);
    llama_backend_free();
    return 0;
}
