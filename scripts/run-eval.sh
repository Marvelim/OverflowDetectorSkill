#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
BENCH_DIR="${ROOT_DIR}/benchmarks/jars"

run_case() {
    local label="$1"
    shift
    echo "============================================================"
    echo "Benchmark: ${label}"
    echo "============================================================"
    "${ROOT_DIR}/scripts/run.sh" "$@"
}

# 1. Real-world CVE differential pairs
run_case "snappy-java 1.1.10.0 (vulnerable)" \
    "${BENCH_DIR}/snappy-java-1.1.10.0.jar"

run_case "snappy-java 1.1.10.1 (incomplete patch)" \
    "${BENCH_DIR}/snappy-java-1.1.10.1.jar"

run_case "jackson-dataformat-protobuf 2.21.7 (vulnerable)" \
    "${BENCH_DIR}/jackson-dataformat-protobuf-2.21.7.jar" \
    --cp "${BENCH_DIR}/jackson-core-2.21.7.jar"

run_case "jackson-dataformat-protobuf 2.21.8 (patched)" \
    "${BENCH_DIR}/jackson-dataformat-protobuf-2.21.8.jar" \
    --cp "${BENCH_DIR}/jackson-core-2.21.8.jar"

# 2. Open-source AI / LLM / Vector-Search libraries
run_case "ai.djl:api 0.31.1 (AWS Deep Java Library)" \
    "${BENCH_DIR}/api-0.31.1.jar"

run_case "jlama-core 0.8.4 (Java LLM Inference Engine)" \
    "${BENCH_DIR}/jlama-core-0.8.4.jar"

run_case "lucene-core 9.12.0 (Apache Lucene / HNSW Vector Engine)" \
    "${BENCH_DIR}/lucene-core-9.12.0.jar"
