"""Build native hidtracker_helper for arm64-v8a into app/src/main/jniLibs/arm64-v8a/libhidtracker_helper.so."""
import os
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "native", "hidtracker_helper.cpp")
OUT_DIR = os.path.join(ROOT, "app", "src", "main", "jniLibs", "arm64-v8a")
OUT_BIN = os.path.join(OUT_DIR, "libhidtracker_helper.so")

NDK_ROOT = os.environ.get("ANDROID_NDK_HOME", r"C:\Android\Sdk\ndk\27.0.12077973")
CLANG = os.path.join(
    NDK_ROOT,
    "toolchains",
    "llvm",
    "prebuilt",
    "windows-x86_64",
    "bin",
    "aarch64-linux-android28-clang++.cmd",
)


def main() -> int:
    os.makedirs(OUT_DIR, exist_ok=True)
    cmd = [
        CLANG,
        "-O2",
        "-std=c++17",
        "-Wall",
        "-Wextra",
        "-Werror",
        "-static-libstdc++",
        "-fPIE",
        "-pie",
        SRC,
        "-o",
        OUT_BIN,
    ]
    print("Building:", " ".join(cmd))
    res = subprocess.run(cmd, capture_output=True, text=True)
    if res.stdout:
        print(res.stdout)
    if res.stderr:
        print(res.stderr, file=sys.stderr)
    if res.returncode != 0:
        return res.returncode
    print(f"Built OK: {OUT_BIN} ({os.path.getsize(OUT_BIN)} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
