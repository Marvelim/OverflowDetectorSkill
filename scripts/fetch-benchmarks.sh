#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="${ROOT_DIR}/benchmarks/jars"
MAVEN="https://repo1.maven.org/maven2"

mkdir -p "${OUT_DIR}"

fetch() {
    local rel="$1"
    local name
    name="$(basename "${rel}")"
    local dest="${OUT_DIR}/${name}"
    if [[ -f "${dest}" ]]; then
        echo "[skip] ${name}"
        return
    fi
    echo "[fetch] ${name}"
    curl -fsSL "${MAVEN}/${rel}" -o "${dest}"
}

# CVE differential benchmarks (vulnerable vs. patched)
fetch "org/xerial/snappy/snappy-java/1.1.10.0/snappy-java-1.1.10.0.jar"
fetch "org/xerial/snappy/snappy-java/1.1.10.1/snappy-java-1.1.10.1.jar"
fetch "com/fasterxml/jackson/dataformat/jackson-dataformat-protobuf/2.21.7/jackson-dataformat-protobuf-2.21.7.jar"
fetch "com/fasterxml/jackson/dataformat/jackson-dataformat-protobuf/2.21.8/jackson-dataformat-protobuf-2.21.8.jar"
fetch "com/fasterxml/jackson/core/jackson-core/2.21.7/jackson-core-2.21.7.jar"
fetch "com/fasterxml/jackson/core/jackson-core/2.21.8/jackson-core-2.21.8.jar"

# Open-source AI / LLM / Vector-Search benchmarks
fetch "ai/djl/api/0.31.1/api-0.31.1.jar"
fetch "com/github/tjake/jlama-core/0.8.4/jlama-core-0.8.4.jar"
fetch "org/apache/lucene/lucene-core/9.12.0/lucene-core-9.12.0.jar"

echo "Benchmarks ready in ${OUT_DIR}"
