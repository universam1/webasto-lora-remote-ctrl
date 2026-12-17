# ESP-IDF project file, used by [env:sender] and [env:receiver] (Arduino as an IDF component).
cmake_minimum_required(VERSION 3.16.0)
# Environments whose name ends in nowifi add sdkconfig.nowifi.defaults (WEBASTO_NO_WIFI, docs/firmware.md).
if(CMAKE_BINARY_DIR MATCHES "nowifi$")
  set(SDKCONFIG_DEFAULTS "${CMAKE_CURRENT_LIST_DIR}/sdkconfig.defaults;${CMAKE_CURRENT_LIST_DIR}/sdkconfig.nowifi.defaults")
endif()
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
# project() lands in the app descriptor of the image as project_name; the OTA update over BLE refuses an image whose
# name differs from the running one (lib/webasto_core/ota_xfer.h). The role comes from the PlatformIO env name.
get_filename_component(WEBASTO_ENV ${CMAKE_BINARY_DIR} NAME)
if(WEBASTO_ENV MATCHES "nowifi$")
  # A build without WiFi is another flavour: BLE OTA must not move a device between the two.
  if(WEBASTO_ENV MATCHES "^sender")
    project(webasto_sender_nowifi)
  else()
    project(webasto_receiver_nowifi)
  endif()
elseif(WEBASTO_ENV MATCHES "^sender")
  project(webasto_sender)
elseif(WEBASTO_ENV MATCHES "wbus")
  project(webasto_receiver_wbus)
else()
  project(webasto_receiver)
endif()
