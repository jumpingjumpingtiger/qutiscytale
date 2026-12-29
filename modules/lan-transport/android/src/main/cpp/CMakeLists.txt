# agent.27 Phase 1 — optional native build (disabled by default in build.gradle).
cmake_minimum_required(VERSION 3.22.1)
project(lanquic)

add_library(lanquic SHARED quic_jni_stub.cpp)

find_library(log-lib log)
target_link_libraries(lanquic ${log-lib})

# When MSQUIC_ROOT is set, replace stub with real MsQuic linkage:
#   include_directories(${MSQUIC_ROOT}/include)
#   add_library(msquic SHARED IMPORTED)
#   set_target_properties(msquic PROPERTIES IMPORTED_LOCATION ...)
#   target_link_libraries(lanquic msquic ${log-lib})
