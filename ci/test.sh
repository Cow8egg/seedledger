#!/usr/bin/env bash
# Usage: bash ci/test.sh on a Linux x86_64 runner with Docker, Python and Java 21.
set -euo pipefail
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
fetch_checked() {
  curl -fsSL --retry 2 --max-time 180 "$1" -o "$scratch/$2"
  echo "$3  $scratch/$2" | sha256sum -c -
}
fetch_checked https://github.com/kubernetes-sigs/kind/releases/download/v0.33.0/kind-linux-amd64 kind aee6151561422756b764a4ae28e7f44cda5af5a9eead3cc9985112b1de8d8e0d
fetch_checked https://dl.k8s.io/release/v1.37.0/bin/linux/amd64/kubectl kubectl 6129359f4e1f3848a5572ccb0b26cf28b8ca08cef38c95a765b2f64a2c961a2f
fetch_checked https://repo.maven.apache.org/maven2/com/google/googlejavaformat/google-java-format/1.28.0/google-java-format-1.28.0-all-deps.jar format.jar 32342e7c1b4600f80df3471da46aee8012d3e1445d5ea1be1fb71289b07cc735
chmod +x "$scratch/kind" "$scratch/kubectl"
python3 -m venv "$scratch/env"
export PATH="$scratch:$scratch/env/bin:$PATH"
pip install black==26.12.0 mypy==2.5.0 flake8==7.5.0
java -jar "$scratch/format.jar" --dry-run --set-exit-if-changed src/seedledger/*.java tests/seedledger/*.java
black --check lab examples
flake8 --max-line-length=120 lab examples
mypy --cache-dir="$scratch/cache" --check-untyped-defs lab examples
bash -n run
bash -n seedledger
./run test
./run local
./run study --repeats 50
./run demo
