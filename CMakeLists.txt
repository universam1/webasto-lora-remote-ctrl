# ESP-IDF project file, used by [env:sender] and [env:receiver] (Arduino as an IDF component).
cmake_minimum_required(VERSION 3.16.0)
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
# project() lands in the app descriptor of the image as project_name; the OTA update over BLE refuses an image whose
# name differs from the running one (lib/webasto_core/ota_xfer.h). The role comes from the PlatformIO env name.
get_filename_component(WEBASTO_ENV ${CMAKE_BINARY_DIR} NAME)
if(WEBASTO_ENV STREQUAL "sender")
  project(webasto_sender)
elseif(WEBASTO_ENV STREQUAL "light")
  project(webasto_light)
elseif(WEBASTO_ENV MATCHES "wbus")
  project(webasto_receiver_wbus)
else()
  project(webasto_receiver)
endif()
