# [env:receiver_idf*] and [env:sender_idf] only: replaces build_src_filter (ESP-IDF ignores it).
# PlatformIO builds every environment in .pio/build/<env>, so the role comes from that name.
if(CMAKE_BINARY_DIR MATCHES "sender_idf")
  file(GLOB_RECURSE SRCS sender/*.cpp ../lib/*/*.cpp)
else()
  file(GLOB_RECURSE SRCS receiver/*.cpp ../lib/*/*.cpp)
endif()
file(GLOB LIBINC LIST_DIRECTORIES true ../lib/*)
idf_component_register(SRCS ${SRCS} INCLUDE_DIRS . ../include ${LIBINC})
# -Werror=switch in mqtt_client.cpp; the Arduino build does not treat it as an error.
target_compile_options(${COMPONENT_LIB} PRIVATE -Wno-error=switch -Wno-error)
