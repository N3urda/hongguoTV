cmake_minimum_required(VERSION 3.22)
project(HongguoMaterialTests LANGUAGES CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_AUTOMOC ON)
find_package(Qt6 REQUIRED COMPONENTS Quick Test)
add_executable(materialcoordinates_test materialcoordinates_test.cpp ../../materialcoordinates.cpp ../../materialcoordinates.h)
target_link_libraries(materialcoordinates_test PRIVATE Qt6::Quick Qt6::Test)
add_executable(contentconverter_test contentconverter_test.cpp)
target_link_libraries(contentconverter_test PRIVATE Qt6::Core Qt6::Test)
qt_add_resources(contentconverter_test content_data PREFIX "/chinese-content" BASE "${CMAKE_CURRENT_SOURCE_DIR}/../../../../assets/chinese-content" FILES
 "${CMAKE_CURRENT_SOURCE_DIR}/../../../../assets/chinese-content/s2twp.bin"
 "${CMAKE_CURRENT_SOURCE_DIR}/../../../../assets/chinese-content/index.json")

enable_testing()
add_executable(gpuqueryring_test gpuqueryring_test.cpp)
foreach(test_name materialcoordinates_test contentconverter_test gpuqueryring_test)
    add_test(NAME ${test_name} COMMAND ${test_name})
endforeach()
set_tests_properties(materialcoordinates_test PROPERTIES ENVIRONMENT "QT_QPA_PLATFORM=offscreen")
