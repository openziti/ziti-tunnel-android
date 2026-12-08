cmake_minimum_required(VERSION 3.22.1)

message(NOTICE "dependencies built in ${DEPS_DIR}")
message(NOTICE "building for ${ANDROID_ABI}")
if (${ANDROID_ABI} STREQUAL "arm64-v8a")
    set(deps_abi_path "${DEPS_DIR}/arm64-android/vcpkg_installed/arm64-android")
elseif (${ANDROID_ABI} STREQUAL "armeabi-v7a")
    set(deps_abi_path "${DEPS_DIR}/arm-android/vcpkg_installed/arm-neon-android")
elseif (${ANDROID_ABI} STREQUAL "x86")
    set(deps_abi_path "${DEPS_DIR}/x86-android/vcpkg_installed/x86-android")
elseif (${ANDROID_ABI} STREQUAL "x86_64")
    set(deps_abi_path "${DEPS_DIR}/x64-android/vcpkg_installed/x64-android")
endif ()

message(NOTICE "deps_abi_path = ${deps_abi_path}")

set(CMAKE_FIND_ROOT_PATH "${deps_abi_path}")
set(ENV{PKG_CONFIG_PATH} "${deps_abi_path}/lib/pkgconfig")

# Declares the project name. The project name can be accessed via ${ PROJECT_NAME},
# Since this is the top level CMakeLists.txt, the project name is also accessible
# with ${CMAKE_PROJECT_NAME} (both CMake variables are in-sync within the top level
# build script scope).
project("tunnel")

set(ZITI_BUILD_TESTS OFF)
set(ZITI_BUILD_PROGRAMS OFF)
set(ZITI_TUNNEL_BUILD_TESTS OFF)
set(EXCLUDE_PROGRAMS ON)

add_library(${CMAKE_PROJECT_NAME} SHARED
        tunnel.cpp
        keychain.cpp
        netif.cpp
        logging.cpp
)

if (SANITIZE STREQUAL "hwasan")
    if (NOT (CMAKE_ANDROID_ARCH STREQUAL "arm64"))
        message(WARNING "sanitizer[${SANITIZE}] not supported on ${CMAKE_ANDROID_ARCH}")
        set(do_not_sanitize ON)
    endif ()
endif()

message(NOTICE "do_not_sanitize = ${do_not_sanitize}")

if (SANITIZE AND NOT do_not_sanitize)
    get_filename_component(HINT_PATH ${ANDROID_C_COMPILER} DIRECTORY)
    set(ARCH_STR ${CMAKE_ANDROID_ARCH})
    message(NOTICE "SANITIZE = ${SANITIZE}")
    message(NOTICE "HINT_PATH = ${HINT_PATH}")
    message(NOTICE "ARCH_STR = ${ARCH_STR}")

    if (${SANITIZE} STREQUAL "hwasan")
        target_compile_options(${CMAKE_PROJECT_NAME} PUBLIC -fsanitize=hwaddress -fno-omit-frame-pointer)
        target_link_options(${CMAKE_PROJECT_NAME} PUBLIC -fsanitize=hwaddress)
    else()
        message(WARNING "sanitizer ${SANITIZE} not supported")
    endif ()
endif (SANITIZE AND NOT do_not_sanitize)

target_compile_definitions(${CMAKE_PROJECT_NAME} PRIVATE
        ZITI_LOG_MODULE="${PROJECT_NAME}"
)

target_link_libraries(${CMAKE_PROJECT_NAME}
        android
        log
)

# NDK r30 clang expands the bionic `errno` macro inside lwip's
# `#include LWIP_ERRNO_INCLUDE` (<errno.h> generated via macro), producing
# fatal error: '(*__errno()).h' file not found. Force lwip to include
# <errno.h> directly (see LWIP_ERRNO_STDINCLUDE in lwip/errno.h).
add_compile_definitions(LWIP_ERRNO_STDINCLUDE)

# tlsuv TLS backend: BoringSSL from vcpkg, built shared (see tunnel/vcpkg-triplets)
set(TLSUV_TLSLIB boringssl CACHE STRING "tlsuv TLS implementation" FORCE)

if (tunnel_DIR)
    add_subdirectory(${tunnel_DIR} ${CMAKE_CURRENT_BINARY_DIR}/tunnel-sdk)
else (tunnel_DIR)
    include(FetchContent)
    FetchContent_Declare(tun-sdk
            GIT_REPOSITORY http://github.com/openziti/ziti-tunnel-sdk-c.git
            GIT_TAG ${tunnel_sdk_VERSION}
    )
    FetchContent_MakeAvailable(tun-sdk)
endif ()

target_include_directories(${CMAKE_PROJECT_NAME}
        PRIVATE ${ziti-sdk_SOURCE_DIR}/inc_internal
)


target_link_libraries(${CMAKE_PROJECT_NAME}
        ziti-tunnel-sdk-c
        ziti-tunnel-cbs-c
)
