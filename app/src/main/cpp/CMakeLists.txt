cmake_minimum_required(VERSION 3.18)
project(tuneingam C)
add_library(tuneingam SHARED mp3.c)
target_compile_options(tuneingam PRIVATE -O2)
# Android 15 以降の 16KB ページの端末でも読めるように
target_link_options(tuneingam PRIVATE -Wl,-z,max-page-size=16384)
