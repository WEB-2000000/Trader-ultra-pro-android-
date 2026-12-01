cmake_minimum_required(VERSION 3.22.1)
project(sovereign_kernel LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(SOVEREIGN_COMMON_FLAGS
    -O3
    -fno-exceptions
    -fno-rtti
    -ffp-contract=fast
    -fstrict-aliasing
    -Wall
    -Wextra
    -Werror
)

if(ANDROID)
    add_library(sovereign_kernel SHARED
        src/unified_kernel.cpp
        src/jni_bridge.cpp
    )

    target_include_directories(sovereign_kernel PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/include
        ${CMAKE_CURRENT_SOURCE_DIR}/src
    )

    target_compile_options(sovereign_kernel PRIVATE ${SOVEREIGN_COMMON_FLAGS})

    if(ANDROID_ABI STREQUAL "arm64-v8a")
        target_compile_options(sovereign_kernel PRIVATE -march=armv8-a+simd)
    endif()

    find_library(log-lib log)
    target_link_libraries(sovereign_kernel ${log-lib} m)
else()
    add_library(sovereign_kernel_static STATIC
        src/unified_kernel.cpp
    )
    target_include_directories(sovereign_kernel_static PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
        ${CMAKE_CURRENT_SOURCE_DIR}/src
    )
    target_compile_options(sovereign_kernel_static PRIVATE ${SOVEREIGN_COMMON_FLAGS})
endif()

option(SOVEREIGN_BUILD_HOST_TESTS "Build standalone deterministic C++20 audit test suite" ON)
if(SOVEREIGN_BUILD_HOST_TESTS AND NOT ANDROID)
    add_executable(sovereign_kernel_tests
        tests/kernel_audit_tests.cpp
    )
    target_link_libraries(sovereign_kernel_tests PRIVATE sovereign_kernel_static m)
    target_compile_options(sovereign_kernel_tests PRIVATE ${SOVEREIGN_COMMON_FLAGS})

    add_executable(sovereign_entry_gates_tests
        tests/test_entry_gates.cpp
    )
    target_link_libraries(sovereign_entry_gates_tests PRIVATE sovereign_kernel_static m)
    target_compile_options(sovereign_entry_gates_tests PRIVATE ${SOVEREIGN_COMMON_FLAGS})
endif()
