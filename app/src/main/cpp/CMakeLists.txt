cmake_minimum_required(VERSION 3.22)
project(mishka)

# 体积优化
set(MISHKA_C_OPTS -Os -fvisibility=hidden -ffunction-sections -fdata-sections)
set(MISHKA_LINK_OPTS -Wl,--gc-sections -Wl,--strip-all -Wl,--exclude-libs,ALL)

# libmihomo.so（IMPORTED）：cgo c-shared
set(MIHOMO_CORE_DIR "${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}")
add_library(mihomo_imported SHARED IMPORTED)
set_target_properties(mihomo_imported PROPERTIES
        IMPORTED_LOCATION "${MIHOMO_CORE_DIR}/libmihomo.so"
        IMPORTED_SONAME "libmihomo.so")

# libmishka_jni.so：薄 JNI 桥
add_library(mishka_jni SHARED mishka_jni.c vpn_jni.c)
target_include_directories(mishka_jni PRIVATE "${MIHOMO_CORE_DIR}")
target_link_libraries(mishka_jni PRIVATE log mihomo_imported)
target_compile_options(mishka_jni PRIVATE ${MISHKA_C_OPTS})
target_link_options(mishka_jni PRIVATE ${MISHKA_LINK_OPTS})
