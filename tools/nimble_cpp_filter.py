# esp-nimble-cpp 2.6.0 on IDF 4.4:
# - NimBLEStream needs the NimBLE port of IDF >= 5 (ble_npl_event_deinit); the project does not use it, so leave
#   it out of the build.
# - NimBLEScan.cpp (Victron scan) compares the result of ble_npl_callout_init() with 0, but that function returns
#   void in the IDF 4.4 port. The build compiles a patched copy; the library in .pio stays untouched.
import os

Import("env")

OLD = "m_srTimerInitialized = ble_npl_callout_init(&m_srTimer, nimble_port_get_dflt_eventq(), NimBLEScan::srTimerCb, nullptr) == 0;"
NEW = ("ble_npl_callout_init(&m_srTimer, nimble_port_get_dflt_eventq(), NimBLEScan::srTimerCb, nullptr);\n"
       "        m_srTimerInitialized = true;")


def patch_scan(node):
    src = node.srcnode().get_abspath()  # the node itself sits in the build directory
    with open(src, encoding="utf-8") as f:
        text = f.read()
    if OLD not in text:
        return node  # a library version that does not need the patch
    out_dir = os.path.join(env.subst("$BUILD_DIR"), "patched")
    os.makedirs(out_dir, exist_ok=True)
    out = os.path.join(out_dir, "NimBLEScan.cpp")
    with open(out, "w", encoding="utf-8") as f:
        f.write(text.replace(OLD, NEW))
    return env.File(out)


def fix_nimble(node):
    if node.name == "NimBLEStream.cpp":
        return None
    if node.name == "NimBLEScan.cpp" and "esp-nimble-cpp" in node.get_abspath():
        return patch_scan(node)
    return node


env.AddBuildMiddleware(fix_nimble, "*/esp-nimble-cpp/src/*.cpp")
