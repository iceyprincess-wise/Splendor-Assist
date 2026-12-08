# splendor_rust — Rust vision layer

Phase 0 (piece 2): chain proof only. The crate builds to a staticlib
(`libsplendor_rust.a`) that CMake links into `libsplendor_native.so`
alongside the remaining `.c` files. The only Rust function is
`nativeHelloRust` (returns 42, never called by the app).

## Normal build

Via Gradle — the CMake step runs cargo itself (`--offline`, vendored
crates, linker/ar from the NDK). No manual cargo step needed.

## Standalone build (harness / debugging)

```sh
export PATH="$HOME/.cargo/bin:$PATH"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar"
cargo build --release --target aarch64-linux-android --offline --locked
# -> target/aarch64-linux-android/release/libsplendor_rust.a
```

`ANDROID_NDK` is `~/Android/Sdk/ndk/28.2.13676358` in the sandbox (CI: the
same version, installed by the workflow). The `rust-toolchain.toml` at the
repo root pins the compiler to 1.100.1.
