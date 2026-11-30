# esp-nimble-cpp 2.6.0: NimBLEStream needs the NimBLE port of IDF >= 5 (ble_npl_event_deinit);
# the project does not use it, so leave it out of the IDF 4.4 build.
Import("env")


def skip_stream(node):
    return None if node.name == "NimBLEStream.cpp" else node


env.AddBuildMiddleware(skip_stream, "*/esp-nimble-cpp/src/NimBLEStream.cpp")
