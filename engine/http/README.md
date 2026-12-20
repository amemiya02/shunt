# engine:http

HTTP/HTTPS, HLS and DASH downloads. The transfer engine is the Rust crate in `rust/` (`shunt_http`);
Kotlin talks to it through UniFFI bindings over JNA. `RustHttpEngine` adapts it to `DownloadEngine`.

```
rust/                    Rust crate (tokio + reqwest/rustls, UniFFI proc-macros)
  src/lib.rs             FFI surface: NativeHttpEngine, Native* records/enums
  tests/                 integration tests against an in-process HTTP server
  uniffi-bindgen/        bindgen binary used by generate-bindings.sh
  uniffi.toml            Kotlin package/library name for the bindings
src/main/kotlin/app/shunt/engine/http/
  RustHttpEngine.kt      DownloadEngine implementation
  ffi/shunt_http.kt      GENERATED bindings, checked in, do not edit
src/main/jniLibs/        GENERATED libshunt_http.so per ABI (gitignored)
build-native.sh          cargo-ndk release build into src/main/jniLibs
generate-bindings.sh     regenerates ffi/shunt_http.kt
```

## Native libraries

`preBuild` depends on `:engine:http:buildRustNative`, which runs `build-native.sh` when anything under
`rust/src`, the Cargo manifests, `.cargo/config.toml` or the script changed. Requirements: Rust with the
`aarch64-linux-android`, `armv7-linux-androideabi` and `x86_64-linux-android` targets, `cargo-ndk`, and
an NDK (`ANDROID_NDK_HOME`, default `/opt/homebrew/share/android-commandlinetools/ndk/29.0.14206865`).

- `SHUNT_ABIS="arm64-v8a"` limits the ABIs for faster local builds.
- `-Pshunt.skipRust=true` skips the task and packages whatever is already in `src/main/jniLibs`.

Release libraries are size-optimised (`opt-level = "s"`, fat LTO, stripped) and keep `panic = "unwind"`
so a Rust panic surfaces as a Kotlin exception instead of aborting the process. Every LOAD segment is
16 KB aligned (`rust/.cargo/config.toml`); the script verifies this with `llvm-readelf`.

## Regenerating the Kotlin bindings

Run `./generate-bindings.sh` after changing anything exported to Kotlin (`#[uniffi::export]`,
`uniffi::Record`, `uniffi::Enum`, `uniffi::Error`, `uniffi::Object`). It builds the host library and runs
`uniffi-bindgen` in library mode, rewriting `src/main/kotlin/app/shunt/engine/http/ffi/shunt_http.kt`.
Commit the regenerated file together with the Rust change; the bindings verify the library's API
checksums at load time, so a mismatch fails fast instead of corrupting calls.

## Tests

```
cd rust && cargo test          # unit + integration tests (HTTP, HLS, DASH) on the host
./gradlew :engine:http:testDebugUnitTest
```
