// Copyright 2026 JotInput maintainers
//
// Redistribution and use in source and binary forms, with or without
// modification, are permitted provided that the following conditions are
// met:
//
//     * Redistributions of source code must retain the above copyright
// notice, this list of conditions and the following disclaimer.
//     * Redistributions in binary form must reproduce the above
// copyright notice, this list of conditions and the following disclaimer
// in the documentation and/or other materials provided with the
// distribution.
//     * Neither the name of the copyright holder nor the names of its
// contributors may be used to endorse or promote products derived from
// this software without specific prior written permission.
//
// THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
// "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
// LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
// A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
// OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
// SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
// LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
// DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
// THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
// (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
// OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

#include <algorithm>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <memory>
#include <string>
#include <utility>
#include <vector>

#include "absl/container/flat_hash_set.h"
#include "absl/flags/flag.h"
#include "absl/log/check.h"
#include "absl/log/log.h"
#include "absl/status/statusor.h"
#include "absl/strings/str_split.h"
#include "absl/strings/string_view.h"
#include "base/file/temp_dir.h"
#include "base/init_mozc.h"
#include "base/system_util.h"
#include "composer/composer.h"
#include "composer/table.h"
#include "config/config_handler.h"
#include "converter/candidate.h"
#include "converter/converter_interface.h"
#include "converter/segments.h"
#include "engine/engine.h"
#include "engine/eval_engine_factory.h"
#include "protocol/commands.pb.h"
#include "protocol/config.pb.h"
#include "request/conversion_request.h"
#include "request/request_test_util.h"

ABSL_FLAG(std::string, data_file, "", "Path to mozc.data engine data file");
ABSL_FLAG(std::string, data_type, "oss", "Engine data type (oss)");
ABSL_FLAG(std::string, engine_type, "desktop", "Engine type: desktop or mobile");
ABSL_FLAG(std::string, request_type, "auto",
          "Request type: auto (conversion for desktop, prediction for mobile), conversion, or prediction");
ABSL_FLAG(std::string, input_tsv, "", "Input TSV file: id<TAB>context_prev<TAB>reading");
ABSL_FLAG(std::string, output_jsonl, "", "Output JSONL file path");
ABSL_FLAG(int32_t, max_candidates, 20, "Maximum deduplicated candidates emitted per conversion segment");
ABSL_FLAG(int32_t, max_conversion_candidates_size, 200, "ConversionRequest max_conversion_candidates_size");

namespace {

using ::mozc::ConversionRequest;
using ::mozc::ConversionRequestBuilder;
using ::mozc::ConverterInterface;
using ::mozc::Engine;
using ::mozc::Segment;
using ::mozc::Segments;
using ::mozc::TempDirectory;
using ::mozc::composer::Composer;
using ::mozc::composer::Table;
using ::mozc::converter::Candidate;

void AppendJsonEscaped(absl::string_view input, std::string* out) {
  out->push_back('"');
  for (unsigned char c : input) {
    switch (c) {
      case '"':
        out->append("\\\"");
        break;
      case '\\':
        out->append("\\\\");
        break;
      case '\b':
        out->append("\\b");
        break;
      case '\f':
        out->append("\\f");
        break;
      case '\n':
        out->append("\\n");
        break;
      case '\r':
        out->append("\\r");
        break;
      case '\t':
        out->append("\\t");
        break;
      default:
        if (c < 0x20) {
          char buf[8];
          std::snprintf(buf, sizeof(buf), "\\u%04x", static_cast<unsigned int>(c));
          out->append(buf);
        } else {
          out->push_back(static_cast<char>(c));
        }
        break;
    }
  }
  out->push_back('"');
}

}  // namespace

int main(int argc, char** argv) {
  mozc::InitMozc(argv[0], &argc, &argv);

  const std::string data_file = absl::GetFlag(FLAGS_data_file);
  const std::string data_type = absl::GetFlag(FLAGS_data_type);
  const std::string engine_type = absl::GetFlag(FLAGS_engine_type);
  const std::string request_type_flag = absl::GetFlag(FLAGS_request_type);
  const std::string input_tsv = absl::GetFlag(FLAGS_input_tsv);
  const std::string output_jsonl = absl::GetFlag(FLAGS_output_jsonl);
  const int32_t max_candidates = std::max<int32_t>(1, absl::GetFlag(FLAGS_max_candidates));
  const int32_t max_conv_cands =
      std::max<int32_t>(1, absl::GetFlag(FLAGS_max_conversion_candidates_size));

  CHECK(!data_file.empty()) << "--data_file is required";
  CHECK(!input_tsv.empty()) << "--input_tsv is required";
  CHECK(!output_jsonl.empty()) << "--output_jsonl is required";
  CHECK(engine_type == "desktop" || engine_type == "mobile")
      << "Invalid --engine_type: " << engine_type;
  CHECK(request_type_flag == "auto" || request_type_flag == "conversion" ||
        request_type_flag == "prediction")
      << "Invalid --request_type: " << request_type_flag;
  const bool use_prediction =
      (request_type_flag == "prediction") ||
      (request_type_flag == "auto" && engine_type == "mobile");

  absl::StatusOr<TempDirectory> temp_dir = TempDirectory::Default().CreateTempDirectory();
  CHECK_OK(temp_dir);
  mozc::SystemUtil::SetUserProfileDirectory(temp_dir->path());

  absl::StatusOr<std::unique_ptr<Engine>> create_result =
      mozc::CreateEvalEngine(data_file, data_type);
  CHECK_OK(create_result);
  std::unique_ptr<Engine> engine = *std::move(create_result);
  std::shared_ptr<const ConverterInterface> converter = engine->GetConverter();
  CHECK(converter != nullptr);

  mozc::config::Config config = mozc::config::ConfigHandler::DefaultConfig();
  config.set_history_learning_level(mozc::config::Config::NO_HISTORY);

  mozc::commands::Request request;
  if (engine_type == "mobile") {
    mozc::request_test_util::FillMobileRequest(&request);
    config.set_use_kana_modifier_insensitive_conversion(true);
    config.set_use_typing_correction(true);
  }

  auto table = Table::GetSharedDefaultTable();
  std::ifstream fin(input_tsv);
  CHECK(fin.is_open()) << "Cannot open input TSV: " << input_tsv;
  std::ofstream fout(output_jsonl, std::ios::binary);
  CHECK(fout.is_open()) << "Cannot open output JSONL: " << output_jsonl;

  std::string line;
  std::string json_line;
  size_t processed = 0;

  while (std::getline(fin, line)) {
    if (!line.empty() && line.back() == '\r') {
      line.pop_back();
    }
    if (line.empty()) {
      continue;
    }

    std::vector<absl::string_view> fields = absl::StrSplit(line, '\t');
    CHECK_GE(fields.size(), 3u) << "Malformed TSV row (expected 3 columns): " << line;
    const absl::string_view id = fields[0];
    const absl::string_view context_prev = fields[1];
    const absl::string_view reading = fields[2];

    Segments segments;
    segments.set_max_history_segments_size(4);
    bool history_ok = false;
    if (!context_prev.empty()) {
      history_ok = converter->ReconstructHistory(&segments, context_prev);
    }

    Composer composer(table, request, config);
    composer.SetPreeditTextForTestOnly(reading);

    ConversionRequest::Options options = {
        .request_type =
            use_prediction ? ConversionRequest::PREDICTION : ConversionRequest::CONVERSION,
        .max_conversion_candidates_size = max_conv_cands,
        .use_actual_converter_for_realtime_conversion = true,
        .create_partial_candidates =
            (engine_type == "mobile") ? request.mixed_conversion() : false,
    };
    const ConversionRequest conv_req = ConversionRequestBuilder()
                                           .SetComposer(composer)
                                           .SetRequestView(request)
                                           .SetConfigView(config)
                                           .SetOptions(std::move(options))
                                           .Build();

    const auto t0 = std::chrono::steady_clock::now();
    const bool ok = use_prediction ? converter->StartPrediction(conv_req, &segments)
                                   : converter->StartConversion(conv_req, &segments);
    const auto t1 = std::chrono::steady_clock::now();
    const int64_t elapsed_us =
        std::chrono::duration_cast<std::chrono::microseconds>(t1 - t0).count();

    const size_t n_seg = ok ? segments.conversion_segments_size() : 0;
    std::string top1;
    for (size_t i = 0; i < n_seg;) {
      const Segment& seg = segments.conversion_segment(i);
      if (seg.candidates_size() > 0) {
        const Candidate& c0 = seg.candidate(0);
        top1.append(c0.value);
        i += std::max<size_t>(1, c0.effective_converted_segment_count());
      } else {
        top1.append(seg.key());
        i += 1;
      }
    }

    json_line.clear();
    json_line.append("{\"id\":");
    AppendJsonEscaped(id, &json_line);
    json_line.append(",\"ok\":");
    json_line.append(ok ? "true" : "false");
    json_line.append(",\"history_ok\":");
    json_line.append(history_ok ? "true" : "false");
    json_line.append(",\"elapsed_us\":");
    json_line.append(std::to_string(elapsed_us));
    json_line.append(",\"top1\":");
    AppendJsonEscaped(top1, &json_line);
    json_line.append(",\"segments\":[");

    for (size_t i = 0; i < n_seg; ++i) {
      if (i > 0) json_line.push_back(',');
      const Segment& seg = segments.conversion_segment(i);
      json_line.append("{\"key\":");
      AppendJsonEscaped(seg.key(), &json_line);
      json_line.append(",\"candidates\":[");
      absl::flat_hash_set<absl::string_view> seen_vals;
      int32_t emitted = 0;
      for (const Candidate* cand : seg.candidates()) {
        if (!seen_vals.insert(cand->value).second) {
          continue;
        }
        if (emitted > 0) json_line.push_back(',');
        json_line.append("{\"value\":");
        AppendJsonEscaped(cand->value, &json_line);
        json_line.append(",\"cost\":");
        json_line.append(std::to_string(cand->cost));
        json_line.append(",\"wcost\":");
        json_line.append(std::to_string(cand->wcost));
        json_line.append(",\"scost\":");
        json_line.append(std::to_string(cand->structure_cost));
        json_line.append(",\"eff\":");
        json_line.append(
            std::to_string(std::max<size_t>(1, cand->effective_converted_segment_count())));
        json_line.push_back('}');
        emitted++;
        if (emitted >= max_candidates) break;
      }
      json_line.append("]}");
    }
    json_line.append("]}\n");
    fout.write(json_line.data(), static_cast<std::streamsize>(json_line.size()));
    processed++;
  }

  fout.flush();
  CHECK(fout.good()) << "Write error on output JSONL: " << output_jsonl;
  LOG(INFO) << "Processed " << processed << " queries -> " << output_jsonl;
  return 0;
}
