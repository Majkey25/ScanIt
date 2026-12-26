"""Compile the Android kernel and JNI adapters from the checked-out sources."""

import os
from pathlib import Path
import platform
import subprocess
import sys


def build(name: str, ndk: Path, output: Path) -> None:
    if subprocess.check_output(["blood", "--version"], text=True).split()[:2] != ["blood", "0.0.23"]:
        raise SystemExit("Install Blood 0.0.23 and put its bin directory on PATH.")
    host = {"Windows": "windows", "Darwin": "darwin", "Linux": "linux"}[platform.system()]
    llvm = ndk / "toolchains" / "llvm" / "prebuilt" / f"{host}-x86_64" / "bin"
    clang = llvm / ("clang.exe" if os.name == "nt" else "clang")
    env = dict(os.environ, ANDROID_NDK_HOME=str(ndk), BLOOD_CC=str(clang), BLOOD_CPU="generic")
    sources = Path(__file__).resolve().parents[1] / "blood"
    native = output / "arm64-v8a"
    native.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        ["blood", "build", name, "--release", "--target", "android-arm64", "--emit", "cdylib",
         "-o", native / f"lib{name}.so", "--emit-header", output.parent / f"{name}.h"],
        cwd=sources, env=env, check=True,
    )

    # Android selects an APK's supported ABIs from its native libraries. Keep the
    # APK installable on non-arm64 devices, which use the Kotlin implementation.
    for abi, triple in {
        "arm64-v8a": "aarch64-linux-android28",
        "armeabi-v7a": "armv7a-linux-androideabi26",
        "x86": "i686-linux-android26",
        "x86_64": "x86_64-linux-android26",
    }.items():
        dest = output / abi
        dest.mkdir(exist_ok=True)
        library = f"lib{name}_jni.so"
        command = [
            clang, f"--target={triple}", "-std=c11", "-O2", "-fPIC", "-shared",
            "-fvisibility=hidden", "-Wall", "-Wextra", "-Werror",
            "-Wl,-z,defs,-z,max-page-size=16384", f"-Wl,-soname,{library}", "-o", dest / library,
        ]
        if dest == native:
            subprocess.run(
                [*command, "-I", output.parent, sources / "bridge.c", "-L", native, f"-l{name}", "-lm"],
                check=True,
            )
        else:
            subprocess.run([*command, "-x", "c", "-"], check=True, input=(
                b"#include <jni.h>\n"
                b"JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *p) {\n"
                b"    (void)vm; (void)p; return JNI_ERR;\n"
                b"}\n"
            ))


if __name__ == "__main__":
    build(sys.argv[1], Path(sys.argv[2]).resolve(), Path(sys.argv[3]).resolve())
