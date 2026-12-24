cmake_minimum_required(VERSION 3.22.1)

project(pocketssh_pty LANGUAGES CXX)

add_library(pocketssh_pty SHARED pty_bridge.cpp)

target_compile_features(pocketssh_pty PRIVATE cxx_std_17)
target_compile_options(
        pocketssh_pty
        PRIVATE
        -Wall
        -Wextra
        -Wpedantic
        -fvisibility=hidden)

set_target_properties(
        pocketssh_pty
        PROPERTIES
        CXX_VISIBILITY_PRESET hidden
        VISIBILITY_INLINES_HIDDEN YES)
