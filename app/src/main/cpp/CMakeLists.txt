cmake_minimum_required(VERSION 3.22.1)
project(bench C)

add_library(bench SHARED bench.c)
# Always optimize: debug builds would otherwise measure -O0 loops instead of memory.
target_compile_options(bench PRIVATE -O3 -Wall -Wextra)
