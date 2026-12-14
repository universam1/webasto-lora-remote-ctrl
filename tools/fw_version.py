"""PlatformIO pre-build script: FW_VERSION from the newest git tag vX.Y.Z.

On the tag itself: "2.22.0". After it: "2.22.0-3-g1a2b3c4", with "-dirty" for local changes.
Without git or tags: "0.0.0-unknown". An explicit -D FW_VERSION in build_flags wins.
"""
import subprocess

Import("env")  # noqa: F821  (provided by PlatformIO/SCons)


def _describe():
    try:
        out = subprocess.run(
            ["git", "describe", "--tags", "--match", "v[0-9]*", "--dirty"],
            cwd=env.subst("$PROJECT_DIR"),  # noqa: F821
            capture_output=True, text=True, timeout=10, check=True,
        ).stdout.strip()
    except (OSError, subprocess.SubprocessError):
        return "0.0.0-unknown"
    return out[1:] if out.startswith("v") else out or "0.0.0-unknown"


if not any("FW_VERSION" in str(f) for f in env.get("BUILD_FLAGS", [])):  # noqa: F821
    version = _describe()
    print("FW_VERSION", version)
    env.Append(CPPDEFINES=[("FW_VERSION", env.StringifyMacro(version))])  # noqa: F821
