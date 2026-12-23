#!/usr/bin/env bash
set -Eeuo pipefail

# Prepare a report accepted by the ChillCode SonarQube Quality Plugin.
#
# Usage:
#   normalize-mutation-report.sh <tool> <input-path> <output-file>
#     [project-key] [branch] [commit] [source-root]
#
# Inputs:
#   stryker  path to Stryker mutation.json
#   pitest   path to PITest mutations.xml
#   cargo-mutants  path to cargo-mutants' mutants.out/outcomes.json
#   mutant   path to a Ruby mutant session file in .mutant/results/
#   stryker-net  path to Stryker.NET's mutation-report.json
#   stryker4s  path to Stryker4s' report.json
#   mull     path to the JSON of Mull's Elements reporter
#   infection  path to Infection's JSON log
#   gremlins  path to the JSON file of gremlins unleash --output
#   cosmic-ray  path to a file holding the output of cosmic-ray dump
#   mutation-test  path to mutation-test's JUnit report (-f junit)
#   mutmut   path to mutmut's mutants/ directory; source-root is required
#
# The plugin's upload endpoint accepts every report but mutmut's directly, so
# this wrapper only compresses them. mutmut needs the
# bundled Python converter because its raw artifacts are not a stable upload
# format for the plugin.

TOOL="${1:-}"
INPUT_PATH="${2:-}"
OUTPUT_FILE="${3:-}"
PROJECT_KEY="${4:-}"
BRANCH="${5:-main}"
COMMIT="${6:-$(git rev-parse HEAD)}"
SOURCE_ROOT="${7:-}"
SCRIPT_DIRECTORY="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"

if [[ -z "$TOOL" || -z "$INPUT_PATH" || -z "$OUTPUT_FILE" ]]; then
  echo "Usage: $0 <tool> <input-path> <output-file> [project-key] [branch] [commit] [source-root]" >&2
  exit 2
fi

PROJECT_KEY="${PROJECT_KEY:-$(basename "$(git rev-parse --show-toplevel)")}"

case "$TOOL" in
  stryker|pitest|cargo-mutants|mutant|stryker-net|stryker4s|mull|infection|gremlins|cosmic-ray|mutation-test)
    if [[ ! -f "$INPUT_PATH" ]]; then
      echo "Input file not found: $INPUT_PATH" >&2
      exit 1
    fi
    gzip -c -- "$INPUT_PATH" > "${OUTPUT_FILE}.gz"
    ;;
  mutmut)
    if [[ ! -d "$INPUT_PATH" ]]; then
      echo "mutmut input directory not found: $INPUT_PATH" >&2
      exit 1
    fi
    if [[ -z "$SOURCE_ROOT" || ! -d "$SOURCE_ROOT" ]]; then
      echo "mutmut requires an existing source-root as argument 7" >&2
      exit 2
    fi
    python3 "$SCRIPT_DIRECTORY/mutmut_to_stryker.py" \
      "$INPUT_PATH" "$SOURCE_ROOT" "$PROJECT_KEY" \
      | gzip -c > "${OUTPUT_FILE}.gz"
    ;;
  *)
    echo "Unknown tool: $TOOL (supported: stryker, pitest, cargo-mutants, mutant, stryker-net, stryker4s, mull, infection, gremlins, cosmic-ray, mutation-test, mutmut)" >&2
    exit 2
    ;;
esac

printf 'Prepared report: %s\n' "${OUTPUT_FILE}.gz"
