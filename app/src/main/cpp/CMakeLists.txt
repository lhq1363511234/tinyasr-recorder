cmake_minimum_required(VERSION 3.22.1)
project(tinyrecorder C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ---- TinyASR（既有地基，不动）：CI 构建的 Rust 静态库 ----
add_library(tinyasr STATIC IMPORTED)
set_target_properties(tinyasr PROPERTIES IMPORTED_LOCATION ${CMAKE_SOURCE_DIR}/../../../libs/${ANDROID_ABI}/libtinyasr.a)

# ---- llama.cpp 本地小模型引擎（定版方案 §三.A）----
# 版本锁定 v1.2.0（commit 7b923e60af99239b876f33c192b736623ab573cf，与 LlmEngine.LLAMA_CPP_VERSION 同步）。
# 静态链接进 libtinyrecorder.so：不新增 .so、不与 TinyASR 符号冲突、只构建 arm64-v8a（见 app/build.gradle）。
# 模型文件独立下载，不打包进 APK。
include(FetchContent)
# 静态库链入共享 .so 必须 PIC（Android 工具链默认 PIC，显式打开防工具链差异）
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_UI OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
FetchContent_Declare(llama_cpp
    GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
    GIT_TAG v1.2.0
    GIT_SHALLOW TRUE)
FetchContent_MakeAvailable(llama_cpp)

add_library(tinyrecorder SHARED native.cpp llm.cpp)
target_include_directories(tinyrecorder PRIVATE ${llama_cpp_SOURCE_DIR}/include)
target_link_libraries(tinyrecorder tinyasr llama log android dl m)
