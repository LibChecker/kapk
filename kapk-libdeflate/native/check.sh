#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
python3 native/prepare.py
clang -g -O2 -std=c11 -fsanitize=address,undefined -fno-sanitize-recover=all \
    -Ibuild/libdeflate-1.27 native/decoder.c native/check.c -lz -o build/check
build/check
