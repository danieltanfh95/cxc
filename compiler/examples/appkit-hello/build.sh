#!/usr/bin/env bash
# build.sh — build the minimal AppKit hello demo.
#
# appkit is shipped with the compiler (compiler/resources/prelude/
# target/macos/appkit/). `from appkit import Window` in main.cxc
# resolves there automatically; the compiler bundles libappkit.m into
# the clang invocation and the macos target links Cocoa + QuartzCore.
#
# Usage:  ./build.sh

set -euo pipefail

HERE="$( cd -- "$( dirname -- "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )"
COMPILER_DIR="$( cd "$HERE/../.." && pwd )"
BIN_NAME="hello"
OUT_DIR="/tmp/appkit-hello-out"

mkdir -p "$OUT_DIR"
cd "$COMPILER_DIR"
clojure -M -e "
(require '[cxc.build :as b])
(let [r (b/compile-directory-to-file \"$HERE\" \"$BIN_NAME\" \"$OUT_DIR\")]
  (when (seq (:stderr r)) (println \"STDERR:\") (println (:stderr r)))
  (println \"status:\" (:status r) \"bin:\" (:bin-path r)))
"
echo "run it: $OUT_DIR/$BIN_NAME"
