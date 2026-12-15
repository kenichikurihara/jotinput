#!/usr/bin/env python3
"""
Idempotently patches a `google/mozc` source checkout to:
  1. Add `dictionary_ext.txt` to `src/data/dictionary_oss/BUILD.bazel` (`base_dictionary_data`).
  2. Install `mozc_eval_batch_main.cc` and register `//converter:mozc_eval_batch_main` in `src/converter/BUILD.bazel`.
"""

import argparse
import os
import shutil

MOZC_EVAL_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_BATCH_CC = os.path.join(MOZC_EVAL_DIR, "mozc_eval_batch_main.cc")

CONVERTER_BUILD_SNIPPET = """
mozc_cc_binary(
    name = "mozc_eval_batch_main",
    testonly = True,
    srcs = ["mozc_eval_batch_main.cc"],
    deps = [
        ":converter_interface",
        ":segments",
        "//base:init_mozc",
        "//base:system_util",
        "//base/file:temp_dir",
        "//composer",
        "//composer:table",
        "//config:config_handler",
        "//engine",
        "//engine:eval_engine_factory",
        "//protocol:commands_cc_proto",
        "//protocol:config_cc_proto",
        "//request:conversion_request",
        "//request:request_test_util",
        "@com_google_absl//absl/container:flat_hash_set",
        "@com_google_absl//absl/flags:flag",
        "@com_google_absl//absl/log",
        "@com_google_absl//absl/log:check",
        "@com_google_absl//absl/status:statusor",
        "@com_google_absl//absl/strings",
        "@com_google_absl//absl/strings:string_view",
    ],
)
"""


def patch_mozc_tree(mozc_root: str, batch_cc_path: str = DEFAULT_BATCH_CC) -> dict:
    src_dir = os.path.join(mozc_root, "src")
    if not os.path.isdir(src_dir):
        raise FileNotFoundError(f"Expected Mozc src/ directory under {mozc_root!r}")
    if not os.path.isfile(batch_cc_path):
        raise FileNotFoundError(f"Missing batch C++ source: {batch_cc_path}")

    dict_dir = os.path.join(src_dir, "data", "dictionary_oss")
    dict_build = os.path.join(dict_dir, "BUILD.bazel")
    dict_ext = os.path.join(dict_dir, "dictionary_ext.txt")
    conv_dir = os.path.join(src_dir, "converter")
    conv_build = os.path.join(conv_dir, "BUILD.bazel")
    conv_cc_dst = os.path.join(conv_dir, "mozc_eval_batch_main.cc")

    if not os.path.isfile(dict_build):
        raise FileNotFoundError(f"Missing {dict_build}")
    if not os.path.isfile(conv_build):
        raise FileNotFoundError(f"Missing {conv_build}")

    # 1. Empty dictionary_ext.txt placeholder
    created_ext = False
    if not os.path.exists(dict_ext):
        with open(dict_ext, "w", encoding="utf-8", newline="\n") as f:
            f.write("")
        created_ext = True

    # 2. Register dictionary_ext.txt in base_dictionary_data
    with open(dict_build, "r", encoding="utf-8") as f:
        dict_build_text = f.read()

    patched_dict_build = False
    if '"dictionary_ext.txt"' not in dict_build_text:
        anchor = '"dictionary09.txt",'
        if anchor not in dict_build_text:
            raise ValueError(f"Could not find {anchor!r} in {dict_build}")
        new_text = dict_build_text.replace(
            anchor,
            '"dictionary09.txt",\n        "dictionary_ext.txt",',
            1,
        )
        with open(dict_build, "w", encoding="utf-8", newline="\n") as f:
            f.write(new_text)
        patched_dict_build = True

    # 3. Install mozc_eval_batch_main.cc
    shutil.copyfile(batch_cc_path, conv_cc_dst)

    # 4. Append bazel binary rule idempotently
    with open(conv_build, "r", encoding="utf-8") as f:
        conv_build_text = f.read()

    patched_conv_build = False
    if 'name = "mozc_eval_batch_main"' not in conv_build_text:
        sep = "" if conv_build_text.endswith("\n") else "\n"
        with open(conv_build, "w", encoding="utf-8", newline="\n") as f:
            f.write(conv_build_text + sep + CONVERTER_BUILD_SNIPPET.lstrip("\n"))
        patched_conv_build = True

    return {
        "mozcRoot": mozc_root,
        "createdExtPlaceholder": created_ext,
        "patchedDictBuild": patched_dict_build,
        "patchedConverterBuild": patched_conv_build,
        "installedBatchCc": conv_cc_dst,
    }


def main(argv=None) -> None:
    parser = argparse.ArgumentParser(description="Patch google/mozc tree for native batch evaluation.")
    parser.add_argument("--mozc-root", required=True, help="Root of cloned google/mozc repository")
    parser.add_argument("--batch-cc", default=DEFAULT_BATCH_CC)
    args = parser.parse_args(argv)
    import json

    print(json.dumps(patch_mozc_tree(args.mozc_root, batch_cc_path=args.batch_cc), indent=2))


if __name__ == "__main__":
    main()
