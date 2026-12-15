cmake_minimum_required(VERSION 3.18.1)
project(TS)
set(CMAKE_CXX_STANDARD 20)

set(C_FLAGS "-Werror=format -fdata-sections -ffunction-sections -fno-exceptions -fno-rtti -fno-threadsafe-statics")
# 16KB 页对齐(NDK r27 起才默认开启): Android 15/16 的 16KB 页内核设备上,
# 仅 4KB 对齐的 LOAD 段会被动态链接器直接拒载(对 4KB 页设备无副作用)
set(LINKER_FLAGS "-Wl,--hash-style=both -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384")

if (NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    message("Building Release...")

    # -Oz 而非 -O2: 原生侧是低频路径而非热路径, 体积优先于速度;
    # 热路径压力全在 JVM 层, 原生侧无性能敏感区
    set(C_FLAGS "${C_FLAGS} -Oz -fvisibility=hidden -fvisibility-inlines-hidden")
    set(LINKER_FLAGS "${LINKER_FLAGS} -Wl,-exclude-libs,ALL -Wl,--gc-sections")
else ()
    message("Building Debug...")

    add_definitions(-DDEBUG)
endif ()

set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} ${C_FLAGS}")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} ${C_FLAGS}")

set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} ${LINKER_FLAGS}")
set(CMAKE_MODULE_LINKER_FLAGS "${CMAKE_MODULE_LINKER_FLAGS} ${LINKER_FLAGS}")

find_package(cxx REQUIRED CONFIG)
find_library(log-lib log)

# 原生目标已全部移除: hide(2026-12-13, LSPatch/翻译运行时下无法加载)、
# check(2026-12-13 痕迹功能)、crash(进行中改动)先后拆除。
# 当前原生侧仅剩 cpp/common/tslog.h 头文件无编译单元; CMakeLists 保留
# 占位以维持 AGP externalNativeBuild 配置链, 新增 native 目标时在此重建。
# (若长期无 native 目标, 可连同 app/build.gradle.kts 的 externalNativeBuild
#  块一并移除)
