cmake_minimum_required(VERSION 3.18.1)
project("splendor_native" C CXX)

# Native crash breadcrumbs are on by default for every exported JNI entry.
add_compile_definitions(SPLENDOR_BREADCRUMBS=1)

add_library(splendor_native SHARED
  native_breadcrumb.c
  # DEAD-REMOVE: native_input.cpp removed — its only JNI functions
  # (nativeInjectTap, nativeInjectSwipe) had zero Kotlin callers.
  native_kicking_posture.c
  native_agility_physics.c
  native_registration.c
  native_crash_logger.c
  native_arbitration.c
  native_gameplay_compute.c
  native_vision_blob.c
  native_vision_preprocessor.c
  native_shot_scan.c
  # Phase N (N-3/N-4): native_frame_analyzer.c + native_predictive_frame_interp.c
  # removed — their only JNI functions (nativeAnalyzeFrame,
  # nativePredictiveFrameInterpImpl) had zero Kotlin callers. The C files
  # themselves go in the deletion commit; the build stops compiling them here.
  native_direct_input_hook.c
  native_stopper_matrix.c




  native_true_shot.c
  native_optical_variance.c
  native_post_mask.c
  native_ring_scan.c
  native_sa_corrector.c

  native_critical_vector.c
  # 6a: native_speed_compensation.c removed — the TU held only two static
  # helpers (branchless_coerce/select) with zero JNI exports, no Kotlin
  # declaration, and no in-TU users. (Delete the file via delete_file;
  # push_files cannot delete.)
  native_tactical_engines.c

)

find_library(log-lib log)
find_library(android-lib android)
find_library(dl-lib dl)


set_target_properties(splendor_native PROPERTIES POSITION_INDEPENDENT_CODE ON)

target_compile_options(splendor_native PRIVATE
  -fPIC
  -ftls-model=global-dynamic
)

# SPLENDOR_NATIVE_LINK_SHIM_V9_BEGIN
set(SPLENDOR_SHIM_DIR "${CMAKE_CURRENT_SOURCE_DIR}/native-shims/bin")
get_filename_component(SPLENDOR_SHIM_DIR "${SPLENDOR_SHIM_DIR}" ABSOLUTE)

if(NOT EXISTS "${SPLENDOR_SHIM_DIR}/ld.lld")
  message(FATAL_ERROR "SPLENDOR_LINK_SHIM_V9: missing ${SPLENDOR_SHIM_DIR}/ld.lld")
endif()

if(NOT EXISTS "${SPLENDOR_SHIM_DIR}/ld")
  message(FATAL_ERROR "SPLENDOR_LINK_SHIM_V9: missing ${SPLENDOR_SHIM_DIR}/ld")
endif()

target_link_options(splendor_native PRIVATE
  "-B${SPLENDOR_SHIM_DIR}"
  "-Wl,-Bdynamic"
  "-Wl,--no-as-needed"
  "-Wl,-z,max-page-size=16384"
  "-Wl,-z,common-page-size=16384"
)

target_link_libraries(splendor_native PRIVATE
  ${log-lib}
  ${android-lib}
  ${dl-lib}

)
# SPLENDOR_NATIVE_LINK_SHIM_V9_END

# SPLENDOR_V31A_SUPPRESS_UNUSED_LINK_PATH_WARNING_BEGIN
target_compile_options(splendor_native PRIVATE -Wno-unused-command-line-argument)
# SPLENDOR_V31A_SUPPRESS_UNUSED_LINK_PATH_WARNING_END

# SPLENDOR_RUST_BEGIN (Phase 0, piece 2) — Rust vision layer.
# Cargo builds the Rust crate to a staticlib; CMake links it into
# libsplendor_native.so alongside the remaining .c files. The Rust JNI
# symbols are resolved by the JVM at runtime (name lookup), so the staticlib
# MUST be linked --whole-archive or the linker drops its objects.
# Zero behaviour change: the only Rust fn in this piece is nativeHelloRust,
# which the app never calls (chain proof only).
find_program(SPLENDOR_CARGO cargo HINTS "$ENV{HOME}/.cargo/bin")
if(NOT SPLENDOR_CARGO)
  message(FATAL_ERROR "SPLENDOR_RUST: cargo not found — install rustup (https://sh.rustup.rs) and run: rustup target add aarch64-linux-android")
endif()

set(SPLENDOR_RUST_CRATE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../rust")
set(SPLENDOR_RUST_LIB "${SPLENDOR_RUST_CRATE_DIR}/target/aarch64-linux-android/release/libsplendor_rust.a")

# Rust target linker/ar from the same NDK CMake already uses. API level from
# the Android platform (minSdk 26) so the Rust objects load on every device
# the app supports; fall back to 26 when the toolchain does not set it.
if(NOT DEFINED ANDROID_NDK)
  message(FATAL_ERROR "SPLENDOR_RUST: ANDROID_NDK is not set (build via Gradle externalNativeBuild or pass the Android toolchain file)")
endif()
if(DEFINED ANDROID_PLATFORM AND ANDROID_PLATFORM MATCHES "android-([0-9]+)")
  set(SPLENDOR_RUST_API "${CMAKE_MATCH_1}")
else()
  set(SPLENDOR_RUST_API "26")
endif()
set(SPLENDOR_RUST_LINKER "${ANDROID_NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android${SPLENDOR_RUST_API}-clang")
set(SPLENDOR_RUST_AR "${ANDROID_NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar")
if(NOT EXISTS "${SPLENDOR_RUST_LINKER}")
  message(FATAL_ERROR "SPLENDOR_RUST: missing linker ${SPLENDOR_RUST_LINKER}")
endif()

add_custom_command(
  OUTPUT "${SPLENDOR_RUST_LIB}"
  COMMAND ${CMAKE_COMMAND} -E env
    "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=${SPLENDOR_RUST_LINKER}"
    "CARGO_TARGET_AARCH64_LINUX_ANDROID_AR=${SPLENDOR_RUST_AR}"
    "CARGO_NET_OFFLINE=true"
    "${SPLENDOR_CARGO}" build --release --target aarch64-linux-android --offline --locked
  WORKING_DIRECTORY "${SPLENDOR_RUST_CRATE_DIR}"
  DEPENDS
    "${SPLENDOR_RUST_CRATE_DIR}/src/lib.rs"
    "${SPLENDOR_RUST_CRATE_DIR}/Cargo.toml"
    "${SPLENDOR_RUST_CRATE_DIR}/Cargo.lock"
  COMMENT "Building Rust vision lib (splendor_rust)"
  VERBATIM
)
add_custom_target(splendor_rust DEPENDS "${SPLENDOR_RUST_LIB}")
add_dependencies(splendor_native splendor_rust)
target_link_libraries(splendor_native PRIVATE
  "-Wl,--whole-archive"
  "${SPLENDOR_RUST_LIB}"
  "-Wl,--no-whole-archive"
)
# SPLENDOR_RUST_END
