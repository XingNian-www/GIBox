cmake_minimum_required(VERSION 3.27)
project(GIBox LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
include(FetchContent)
set(DOBBY_DEBUG OFF CACHE BOOL "" FORCE)
set(FullFloatingPointRegisterPack ON CACHE BOOL "" FORCE)
set(Plugin.SymbolResolver OFF CACHE BOOL "" FORCE)
set(DOBBY_BUILD_EXAMPLE OFF CACHE BOOL "" FORCE)
set(DOBBY_BUILD_TEST OFF CACHE BOOL "" FORCE)
FetchContent_Declare(dobby_source
 GIT_REPOSITORY https://github.com/jmpews/Dobby.git
 GIT_TAG 0932d69c320e786672361ab53825ba8f4245e9d3)
FetchContent_MakeAvailable(dobby_source)
set(ASTCENC_CLI OFF CACHE BOOL "" FORCE)
set(ASTCENC_ISA_NEON ON CACHE BOOL "" FORCE)
FetchContent_Declare(astcenc_source
 GIT_REPOSITORY https://github.com/ARM-software/astc-encoder.git
 GIT_TAG 27270637eb14e997baaa94a82a8839bae6f8f914)
FetchContent_MakeAvailable(astcenc_source)
add_library(gibox SHARED runtime.cpp bootstrap.cpp dds.cpp astc.cpp vk_hook.cpp)
target_include_directories(gibox PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/bcdec")
target_link_libraries(gibox PRIVATE dobby_static astcenc-neon-static log dl)
target_compile_options(gibox PRIVATE -Wall -Wextra -fexceptions)
target_link_options(gibox PRIVATE -Wl,-z,max-page-size=16384)

# The import compiler is loaded by the app only. The injected renderer reads its validated SPIR-V output.
set(ENABLE_HLSL ON CACHE BOOL "" FORCE)
set(ENABLE_OPT OFF CACHE BOOL "" FORCE)
set(ENABLE_GLSLANG_BINARIES OFF CACHE BOOL "" FORCE)
set(GLSLANG_TESTS OFF CACHE BOOL "" FORCE)
set(GLSLANG_ENABLE_INSTALL OFF CACHE BOOL "" FORCE)
FetchContent_Declare(glslang
 GIT_REPOSITORY https://github.com/KhronosGroup/glslang.git
 GIT_TAG 1062752a891c95b2bfeed9e356562d88f9df84ac)
FetchContent_Declare(spirv_headers
 GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Headers.git
 GIT_TAG 3f17b2af6784bfa2c5aa5dbb8e0e74a607dd8b3b)
FetchContent_MakeAvailable(spirv_headers)
set(SPIRV-Headers_SOURCE_DIR "${spirv_headers_SOURCE_DIR}")
set(SPIRV_SKIP_TESTS ON CACHE BOOL "" FORCE)
set(SPIRV_SKIP_EXECUTABLES ON CACHE BOOL "" FORCE)
FetchContent_Declare(spirv-tools
 GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Tools.git
 GIT_TAG 4d2f0b40bfe290dea6c6904dafdf7fd8328ba346)
FetchContent_MakeAvailable(glslang spirv-tools)
add_library(gibox_shader SHARED shader_compile.cpp)
target_link_libraries(gibox_shader PRIVATE glslang glslang-default-resource-limits SPIRV-Tools-static)
target_link_libraries(gibox PRIVATE SPIRV-Tools-static)
target_compile_definitions(gibox PRIVATE GIBOX_VK_SPIRV_VALIDATION)
target_compile_definitions(gibox_shader PRIVATE ENABLE_HLSL)
target_compile_options(gibox_shader PRIVATE -fexceptions -fvisibility=hidden)
target_link_options(gibox_shader PRIVATE -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL)

FetchContent_Declare(spirv_reflect
 GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Reflect.git
 GIT_TAG 8542f37bd9bb202e6c49dc6a9da364c58c34d2a4
 SOURCE_SUBDIR no-cmake)
FetchContent_MakeAvailable(spirv_reflect)
target_sources(gibox PRIVATE "${spirv_reflect_SOURCE_DIR}/spirv_reflect.c")
target_include_directories(gibox PRIVATE "${spirv_reflect_SOURCE_DIR}")
