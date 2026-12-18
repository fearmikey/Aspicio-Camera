# Desktop harness for the palm timer (see README.md). Not part of the Android build: it compiles
# app/src/main/cpp/PalmDetector.cpp + HandLandmarks.cpp (ONNX Runtime) and PalmHeuristic.cpp (OpenCV core + imgproc)
# against a desktop OpenCV and ONNX Runtime and runs the app's own model.
cmake_minimum_required(VERSION 3.16)

project(palm_harness CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

find_package(OpenCV REQUIRED COMPONENTS core imgproc)

# ONNX Runtime, the version the app uses (gradle/libs.versions.toml): the library from its Python
# wheel (pip install onnxruntime==1.32.0; run.sh finds it) and the C/C++ headers the app's build
# unpacks from the Android AAR (./gradlew :app:unpackOnnxRuntime).
set(ORT_LIBRARY "" CACHE FILEPATH "libonnxruntime.so of the ONNX Runtime version the app uses")
set(ORT_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../app/build/onnxruntime/headers" CACHE PATH
        "ONNX Runtime C/C++ headers")
if(NOT EXISTS "${ORT_LIBRARY}")
    message(FATAL_ERROR "Set ORT_LIBRARY to libonnxruntime.so (pip install onnxruntime==1.32.0, see run.sh)")
endif()
if(NOT EXISTS "${ORT_INCLUDE_DIR}/onnxruntime_cxx_api.h")
    message(FATAL_ERROR "No ONNX Runtime headers in ${ORT_INCLUDE_DIR}: run ./gradlew :app:unpackOnnxRuntime")
endif()
# The wheel ships libonnxruntime.so.1.32.0 but the SONAME is libonnxruntime.so.1 (see
# tools/portrait-harness/CMakeLists.txt).
get_filename_component(ORT_LIBRARY_NAME "${ORT_LIBRARY}" NAME)
string(REGEX REPLACE "^(libonnxruntime\\.so\\.[0-9]+).*$" "\\1" ORT_SONAME "${ORT_LIBRARY_NAME}")
set(ORT_LINK "${CMAKE_BINARY_DIR}/onnxruntime/${ORT_SONAME}")
file(MAKE_DIRECTORY "${CMAKE_BINARY_DIR}/onnxruntime")
file(CREATE_LINK "${ORT_LIBRARY}" "${ORT_LINK}" SYMBOLIC)

set(ENGINE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/cpp")

add_executable(palm_bench main.cpp "${ENGINE_DIR}/HandLandmarks.cpp" "${ENGINE_DIR}/PalmDetector.cpp" "${ENGINE_DIR}/PalmHeuristic.cpp")
target_include_directories(palm_bench PRIVATE "${ENGINE_DIR}" ${OpenCV_INCLUDE_DIRS} "${ORT_INCLUDE_DIR}")
target_link_libraries(palm_bench PRIVATE ${OpenCV_LIBS} "${ORT_LINK}")
target_compile_options(palm_bench PRIVATE -Wall -Wextra)
