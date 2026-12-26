cmake_minimum_required(VERSION 3.22.1)
project(gbaemulator)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# 16 KB page-size alignment for Play (Android 15+). Hoist to shared linker flags so
# libc++_shared and other shared deps inherit the same LOAD segment alignment.
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384")

set(GBA_CORE_LOCK "${CMAKE_CURRENT_LIST_DIR}/../../../../core.lock.json")
set(GBA_CORE_BOOTSTRAP "${CMAKE_CURRENT_LIST_DIR}/../../../../tools/bootstrap-core.py")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${GBA_CORE_LOCK}" "${GBA_CORE_BOOTSTRAP}")

# Gradle supplies explicit cache inputs so changing the core path or mode also
# invalidates an existing externalNativeBuild configuration.
if(NOT DEFINED GBA_CORE_ROOT)
    if(DEFINED ENV{GBA_CORE_OVERRIDE} AND NOT "$ENV{GBA_CORE_OVERRIDE}" STREQUAL "")
        set(GBA_CORE_ROOT "$ENV{GBA_CORE_OVERRIDE}")
        set(GBA_CORE_DEVELOPMENT ON)
    elseif(DEFINED ENV{GBA_EMULATOR_ROOT} AND NOT "$ENV{GBA_EMULATOR_ROOT}" STREQUAL "")
        set(GBA_CORE_ROOT "$ENV{GBA_EMULATOR_ROOT}")
    elseif(EXISTS "${CMAKE_CURRENT_LIST_DIR}/../../../../deps/GBA_Emulator/.git")
        set(GBA_CORE_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../deps/GBA_Emulator")
    else()
        set(GBA_CORE_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../../GBA_Emulator")
        set(GBA_CORE_DEVELOPMENT ON)
    endif()
endif()
get_filename_component(GBA_CORE_ROOT "${GBA_CORE_ROOT}" REALPATH)

find_package(Python3 REQUIRED COMPONENTS Interpreter)
set(GBA_IDENTITY_HEADER "${CMAKE_CURRENT_BINARY_DIR}/gba_engine_identity.h")
set(GBA_VERIFY_CORE
    "${Python3_EXECUTABLE}" "${GBA_CORE_BOOTSTRAP}" --build-identity
    --lock "${GBA_CORE_LOCK}" --dest "${GBA_CORE_ROOT}"
    --identity-header "${GBA_IDENTITY_HEADER}"
)
if(GBA_CORE_DEVELOPMENT)
    list(APPEND GBA_VERIFY_CORE --development)
    set(GBA_BUILD_CORE_ROOT "${GBA_CORE_ROOT}")
else()
    file(READ "${GBA_CORE_LOCK}" lock_json)
    string(JSON locked_revision GET "${lock_json}" core commit)
    set(GBA_BUILD_CORE_ROOT "${CMAKE_CURRENT_BINARY_DIR}/core-${locked_revision}")
    list(APPEND GBA_VERIFY_CORE --snapshot-dir "${GBA_BUILD_CORE_ROOT}")
endif()
execute_process(COMMAND ${GBA_VERIFY_CORE} RESULT_VARIABLE result
    OUTPUT_VARIABLE identity ERROR_VARIABLE detail OUTPUT_STRIP_TRAILING_WHITESPACE)
if(NOT result STREQUAL "0")
    message(FATAL_ERROR "Core dependency verification failed:\n${detail}")
endif()
message(STATUS "GBA core: ${GBA_CORE_ROOT} ${identity}")
if(GBA_CORE_DEVELOPMENT)
    message(WARNING "GBA core development override is NOT QUALIFIED")
endif()

# Recheck on every native build, including builds reusing the CMake cache.
add_custom_target(gba_verify_core
    COMMAND ${GBA_VERIFY_CORE}
    BYPRODUCTS "${GBA_IDENTITY_HEADER}"
    VERBATIM
)

set(GBA_CORE_DIR "${GBA_BUILD_CORE_ROOT}/src/core")
set(GBA_INCLUDE_DIR "${GBA_BUILD_CORE_ROOT}/include")
set(GBA_CORE_MANIFEST "${GBA_BUILD_CORE_ROOT}/cmake/GbaCoreSources.cmake")
if(EXISTS "${GBA_CORE_MANIFEST}")
    include("${GBA_CORE_MANIFEST}")
else()
    # Compatibility for the historical ed73298 pin and pre-manifest dev builds.
    set(GBA_CORE_RUNTIME_SOURCES
        ${GBA_CORE_DIR}/android_core_bridge.cpp
        ${GBA_CORE_DIR}/android_runtime.cpp
        ${GBA_CORE_DIR}/arm7tdmi.cpp
        ${GBA_CORE_DIR}/apu.cpp
        ${GBA_CORE_DIR}/bios.cpp
        ${GBA_CORE_DIR}/core_scheduler.cpp
        ${GBA_CORE_DIR}/core_session.cpp
        ${GBA_CORE_DIR}/dma_controller.cpp
        ${GBA_CORE_DIR}/interrupt_controller.cpp
        ${GBA_CORE_DIR}/io_registers.cpp
        ${GBA_CORE_DIR}/keypad.cpp
        ${GBA_CORE_DIR}/memory_bus.cpp
        ${GBA_CORE_DIR}/ppu_background.cpp
        ${GBA_CORE_DIR}/ppu_renderer.cpp
        ${GBA_CORE_DIR}/ppu_sprites.cpp
        ${GBA_CORE_DIR}/ppu_timing.cpp
        ${GBA_CORE_DIR}/save_state_codec.cpp
        ${GBA_CORE_DIR}/timers.cpp
        ${GBA_CORE_DIR}/wait_state_control.cpp
    )
endif()

find_package(oboe REQUIRED CONFIG)

if(NOT GBA_CORE_RUNTIME_SOURCES)
    message(FATAL_ERROR "The selected core provides no runtime source files")
endif()

add_library(gbaemulator SHARED
    apu_audio_oboe.cpp
    gba_jni.cpp
    ${GBA_CORE_RUNTIME_SOURCES}
)

if(FLOWFRAME_SERIAL_COMPILE)
    set_property(GLOBAL APPEND PROPERTY JOB_POOLS serial_compile=1)
    set_property(TARGET gbaemulator PROPERTY JOB_POOL_COMPILE serial_compile)
endif()

if(FLOWFRAME_LAB)
    target_compile_definitions(gbaemulator PRIVATE FLOWFRAME_LAB)
    target_sources(gbaemulator PRIVATE ../../lab/cpp/lab_audio.cpp)
endif()

add_dependencies(gbaemulator gba_verify_core)

target_include_directories(gbaemulator PRIVATE
    ${CMAKE_CURRENT_BINARY_DIR}
    ${GBA_INCLUDE_DIR}
    ${CMAKE_CURRENT_LIST_DIR}
)

target_compile_options(gbaemulator PRIVATE
    -Wall
    -Wextra
    -O3
)

target_link_libraries(gbaemulator PRIVATE log oboe::oboe)

target_link_options(gbaemulator PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)

# Let Clang inline hot bus/CPU calls across translation units. JNIEXPORT keeps
# the entry points visible. The APK verifier checks both ABIs after stripping.
if(ANDROID AND CMAKE_CXX_COMPILER_ID STREQUAL "Clang")
    target_compile_options(gbaemulator PRIVATE
        -flto=thin -fvisibility=hidden -fvisibility-inlines-hidden)
    target_link_options(gbaemulator PRIVATE -flto=thin "-Wl,--thinlto-jobs=2")
endif()
