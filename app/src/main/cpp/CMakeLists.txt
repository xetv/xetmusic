cmake_minimum_required(VERSION 3.22.1)
project(xetenc C)

if(NOT DEFINED X264_DIR)
    message(FATAL_ERROR "X264_DIR belum diset (hasil build x264 untuk arm64)")
endif()

add_library(x264 STATIC IMPORTED)
set_target_properties(x264 PROPERTIES IMPORTED_LOCATION ${X264_DIR}/lib/libx264.a)

add_library(xetenc SHARED xetenc.c)
target_include_directories(xetenc PRIVATE ${X264_DIR}/include)
target_link_libraries(xetenc x264 m log)
