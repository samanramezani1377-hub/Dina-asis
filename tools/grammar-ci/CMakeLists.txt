cmake_minimum_required(VERSION 3.22)
project(dina_reviewer_grammar_test LANGUAGES C CXX)

include(FetchContent)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_UI OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

FetchContent_Declare(
    llama_cpp
    GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
    GIT_TAG 19cce6919992fdffd92e0ac152caaf1e2b8f254e
    GIT_SHALLOW FALSE
)
FetchContent_MakeAvailable(llama_cpp)

add_executable(reviewer_grammar_parser_test reviewer_grammar_parser_test.cpp)
target_compile_features(reviewer_grammar_parser_test PRIVATE cxx_std_17)
target_include_directories(reviewer_grammar_parser_test PRIVATE "${llama_cpp_SOURCE_DIR}/src")
target_link_libraries(reviewer_grammar_parser_test PRIVATE llama)
