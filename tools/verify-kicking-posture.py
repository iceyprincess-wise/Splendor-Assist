#!/usr/bin/env python3
"""JNI verification harness for app/src/main/cpp/native_kicking_posture.c.

Compiles native_kicking_posture.c directly with gcc + JDK jni.h and runs 6 checks
under `java -Xcheck:jni`:
  T1. <= 60 deg misalignment returns exact target unchanged, adjust=0
  T2. 60.5 deg misalignment applies smooth ramp (< 1 deg shift, no 25 deg cliff)
  T3. 85 deg misalignment applies ~12.5 deg proportional ramp, adjust=0
  T4. 130 deg and 170 deg apply full 25 deg shift, adjust=1, exact sqrtf distance
  T5. Sub-floor noise velocity (< 15 px/s) is ignored as facing
  T6. Bounds clamp + NaN/null/short-array throw IllegalArgumentException
"""
from pathlib import Path
import os
import shutil
import subprocess
import sys
import tempfile

repo = Path(__file__).resolve().parent.parent
c_file = repo / 'app/src/main/cpp/native_kicking_posture.c'
cpp_dir = repo / 'app/src/main/cpp'


def find_jdk() -> Path:
    candidates = [
        os.environ.get('JAVA_HOME'),
        '/usr/lib/jvm/default-java',
        '/usr/lib/jvm/java-17-openjdk-amd64',
        '/usr/lib/jvm/java-21-openjdk-amd64',
    ]
    for cand in candidates:
        if cand and (Path(cand) / 'include' / 'jni.h').is_file():
            return Path(cand)
    javac = shutil.which('javac')
    if javac:
        home = Path(javac).resolve().parent.parent
        if (home / 'include' / 'jni.h').is_file():
            return home
    raise SystemExit('No JDK with include/jni.h found; set JAVA_HOME')


java_home = find_jdk()
cc = shutil.which('gcc') or shutil.which('cc')
if not cc:
    raise SystemExit('No C compiler (gcc/cc) found on PATH')

java_src = r'''package com.assistant;

public class NativeBridge {
    static { System.load(System.getProperty("test.lib")); }

    static native void nativeKickingPostureImpl(
        float carrierX, float carrierY,
        float carrierVx, float carrierVy,
        float targetX, float targetY,
        float pitchWidth, float pitchHeight,
        float[] outBuffer
    );

    static int passed = 0;
    static int failed = 0;

    static void check(String name, boolean cond, String detail) {
        if (cond) {
            System.out.println("PASS: " + name + " (" + detail + ")");
            passed++;
        } else {
            System.out.println("FAIL: " + name + " (" + detail + ")");
            failed++;
        }
    }

    static double shiftDeg(float cx, float cy, float tx, float ty, float rx, float ry) {
        double a0 = Math.atan2(ty - cy, tx - cx);
        double a1 = Math.atan2(ry - cy, rx - cx);
        double d = Math.abs(Math.toDegrees(a1 - a0));
        if (d > 180.0) d = 360.0 - d;
        return d;
    }

    public static void main(String[] args) {
        float[] out = new float[4];
        float cx = 240f, cy = 144f, dist = 100f;
        float tx = cx + dist, ty = cy; // target due east (0 deg)
        float w = 640f, h = 288f;

        // T1: <= 60 deg -> exact target unchanged, adjust=0
        double rad59 = Math.toRadians(59.0);
        nativeKickingPostureImpl(cx, cy, (float)(Math.cos(rad59) * 100), (float)(Math.sin(rad59) * 100), tx, ty, w, h, out);
        check("T1_below_60_unchanged",
            out[0] == tx && out[1] == ty && out[3] == 0f,
            String.format("out=(%.3f,%.3f) bal=%.3f adj=%.1f", out[0], out[1], out[2], out[3]));

        // T2: 60.5 deg -> smooth ramp (< 1 deg shift, no 25 deg cliff)
        double rad605 = Math.toRadians(60.5);
        nativeKickingPostureImpl(cx, cy, (float)(Math.cos(rad605) * 100), (float)(Math.sin(rad605) * 100), tx, ty, w, h, out);
        double s605 = shiftDeg(cx, cy, tx, ty, out[0], out[1]);
        check("T2_smooth_ramp_at_60_5_deg",
            s605 > 0.05 && s605 < 1.0 && out[3] == 0f,
            String.format("shift=%.3f deg (expected ~0.25 deg) adj=%.1f", s605, out[3]));

        // T3: 85 deg -> halfway ramp (~12.5 deg shift), adjust=0
        double rad85 = Math.toRadians(85.0);
        nativeKickingPostureImpl(cx, cy, (float)(Math.cos(rad85) * 100), (float)(Math.sin(rad85) * 100), tx, ty, w, h, out);
        double s85 = shiftDeg(cx, cy, tx, ty, out[0], out[1]);
        check("T3_proportional_ramp_at_85_deg",
            Math.abs(s85 - 12.5) < 0.75 && out[3] == 0f,
            String.format("shift=%.3f deg (expected ~12.5 deg) adj=%.1f", s85, out[3]));

        // T4: 130 deg and 170 deg -> full 25 deg shift, adjust=1, exact sqrtf distance
        double rad130 = Math.toRadians(130.0);
        nativeKickingPostureImpl(cx, cy, (float)(Math.cos(rad130) * 100), (float)(Math.sin(rad130) * 100), tx, ty, w, h, out);
        double s130 = shiftDeg(cx, cy, tx, ty, out[0], out[1]);
        double d130 = Math.hypot(out[0] - cx, out[1] - cy);
        check("T4a_full_25deg_at_130_deg",
            Math.abs(s130 - 25.0) < 0.5 && Math.abs(d130 - dist) < 0.01 && out[3] == 1f,
            String.format("shift=%.3f deg dist=%.4f adj=%.1f", s130, d130, out[3]));

        double rad170 = Math.toRadians(170.0);
        nativeKickingPostureImpl(cx, cy, (float)(Math.cos(rad170) * 100), (float)(Math.sin(rad170) * 100), tx, ty, w, h, out);
        double s170 = shiftDeg(cx, cy, tx, ty, out[0], out[1]);
        check("T4b_full_25deg_at_170_deg",
            Math.abs(s170 - 25.0) < 0.5 && out[3] == 1f,
            String.format("shift=%.3f deg adj=%.1f bal=%.3f", s170, out[3], out[2]));

        // T5: noise velocity (< 15 px/s, e.g. 5 px/s pointing west) must be ignored
        nativeKickingPostureImpl(cx, cy, -5f, 0f, tx, ty, w, h, out);
        check("T5_noise_velocity_ignored",
            out[0] == tx && out[1] == ty && out[2] == 1f && out[3] == 0f,
            String.format("out=(%.3f,%.3f) bal=%.3f adj=%.1f", out[0], out[1], out[2], out[3]));

        // T6: bounds clamp + invalid JNI contract throws IllegalArgumentException
        nativeKickingPostureImpl(10f, 10f, -100f, 0f, 10f, 200f, w, h, out);
        boolean clampedOk = out[0] >= 0f && out[0] <= w && out[1] >= 0f && out[1] <= h && Float.isFinite(out[2]);
        boolean nanRejected = false, nullRejected = false, shortRejected = false;
        try { nativeKickingPostureImpl(Float.NaN, cy, 100f, 0f, tx, ty, w, h, out); } catch (IllegalArgumentException e) { nanRejected = true; }
        try { nativeKickingPostureImpl(cx, cy, 100f, 0f, tx, ty, w, h, null); } catch (IllegalArgumentException e) { nullRejected = true; }
        try { nativeKickingPostureImpl(cx, cy, 100f, 0f, tx, ty, w, h, new float[3]); } catch (IllegalArgumentException e) { shortRejected = true; }
        check("T6_clamp_and_jni_contract",
            clampedOk && nanRejected && nullRejected && shortRejected,
            String.format("clamped=%b nan=%b null=%b short=%b", clampedOk, nanRejected, nullRejected, shortRejected));

        System.out.println("SUMMARY: passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}
'''

with tempfile.TemporaryDirectory(prefix='splendor-kicking-') as td:
    tmp = Path(td)
    lib_path = tmp / 'libkicking_test.so'
    java_dir = tmp / 'com/assistant'
    java_dir.mkdir(parents=True)
    java_file = java_dir / 'NativeBridge.java'
    java_file.write_text(java_src)

    inc_os = 'linux' if sys.platform.startswith('linux') else 'darwin'
    compile_cmd = [
        cc, '-shared', '-fPIC', '-O2', '-Wall', '-Werror',
        f'-I{java_home / "include"}',
        f'-I{java_home / "include" / inc_os}',
        f'-I{cpp_dir}',
        str(c_file),
        '-lm',
        '-o', str(lib_path),
    ]
    res = subprocess.run(compile_cmd, capture_output=True, text=True)
    if res.returncode != 0:
        print(res.stdout)
        print(res.stderr, file=sys.stderr)
        sys.exit(res.returncode)

    javac_cmd = [str(java_home / 'bin/javac'), str(java_file)]
    res = subprocess.run(javac_cmd, capture_output=True, text=True)
    if res.returncode != 0:
        print(res.stdout)
        print(res.stderr, file=sys.stderr)
        sys.exit(res.returncode)

    run_cmd = [
        str(java_home / 'bin/java'),
        '-Xcheck:jni',
        f'-Dtest.lib={lib_path}',
        '-cp', str(tmp),
        'com.assistant.NativeBridge',
    ]
    res = subprocess.run(run_cmd, capture_output=True, text=True)
    print(res.stdout, end='')
    if res.stderr:
        print(res.stderr, end='', file=sys.stderr)
    sys.exit(res.returncode)
