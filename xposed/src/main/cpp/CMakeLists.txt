cmake_minimum_required(VERSION 3.22)
project(step_global C CXX)

find_library(log-lib log)
find_library(dl-lib dl)

# xdl（MIT, HexHacking Team，经 shadowhook 仓库 vendor）：支持 .gnu_debugdata 的符号查找
add_library(xdl STATIC
    xdl/xdl.c
    xdl/xdl_iterate.c
    xdl/xdl_linker.c
    xdl/xdl_lzma.c
    xdl/xdl_util.c)
target_include_directories(xdl PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/xdl)
target_compile_options(xdl PRIVATE -O2 -w)

add_library(step_global SHARED step_global.cpp)
target_compile_options(step_global PRIVATE -O2 -Wall)
target_link_libraries(step_global xdl ${log-lib} ${dl-lib})
