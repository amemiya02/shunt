#!/usr/bin/env bash
# Regenerates the UniFFI Kotlin bindings checked in at
# src/main/kotlin/app/shunt/engine/http/ffi/shunt_http.kt from the Rust crate's exported interface.
# Run it after changing any #[uniffi::export] / uniffi::Record / uniffi::Enum / uniffi::Error item.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CRATE="$HERE/rust"
export PATH="$HOME/.cargo/bin:$PATH"

cd "$CRATE"
cargo build --locked -p shunt_http
case "$(uname -s)" in
  Darwin) LIB="target/debug/libshunt_http.dylib" ;;
  *) LIB="target/debug/libshunt_http.so" ;;
esac
# Library mode picks up rust/uniffi.toml (package name, Android cleaner) through cargo metadata.
cargo run --locked -q -p uniffi-bindgen -- generate --library "$LIB" --language kotlin \
  --out-dir "$HERE/src/main/kotlin" --no-format
echo "generate-bindings.sh: wrote $HERE/src/main/kotlin/app/shunt/engine/http/ffi/shunt_http.kt"
