cmake_minimum_required(VERSION 3.22.1)
project(pockethost C)

# Build the launcher as an executable, but name the output libpocketpython.so so that the Android
# packager places it in nativeLibraryDir (an execute-permitted location on unrooted devices).
add_executable(pocketpython launcher.c)

set_target_properties(pocketpython PROPERTIES
    OUTPUT_NAME "pocketpython"
    PREFIX "lib"
    SUFFIX ".so")

# The launcher resolves libpython via dlopen at runtime; link only the dynamic loader.
target_link_libraries(pocketpython dl)

# Position-independent executable is required for executables on Android.
target_compile_options(pocketpython PRIVATE -fPIE -fvisibility=hidden)
# 16 KB page alignment: required to run on 16 KB page-size devices (Android 15+) and by Google
# Play for new apps. The bundled CPython libraries are already 16 KB aligned (LOAD align 0x4000).
target_link_options(pocketpython PRIVATE -pie "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
