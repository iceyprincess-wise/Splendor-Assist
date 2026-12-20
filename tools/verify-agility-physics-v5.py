#!/usr/bin/env python3
"""Fail-first JNI physics verification harness for native_agility_physics.c.

Compiles app/src/main/cpp/native_agility_physics.c directly with gcc + JDK jni.h
and executes 7 physics checks via java -Xcheck:jni:
  T1. Burst reachability with turnIntensity=0 (no passTargetId) on imminent closing threat
  T2. No 180-deg shieldAngle crossover flip when a fast tackler crosses within leadTimeSec
  T3. Isotropic perspectiveStretchY preservation (stationary vertical pair)
  T4a. Forward-compatible tangential escape angle on head-on defender (cos > 0)
  T4b. No overshoot on trailing defender chasing from behind-right
  T5. No58 same-side sign invariant preserved across all 4 quadrants (45/90/270/315 deg)
  T6. Extreme finite float & NaN/Inf JNI safety (all 10 outputs finite)

Expected results:
  - On base commit 64af24c762d7ccc11eaa2a568a9ff5f51913038f: 1 passed (T5), 6 failed (exit 1)
  - On Agility V5: 7 passed, 0 failed (exit 0)
"""
from pathlib import Path
import os
import shutil
import subprocess
import sys
import tempfile

repo = Path(__file__).resolve().parent.parent
c_file = repo / 'app/src/main/cpp/native_agility_physics.c'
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

    static native void nativeAgilityPhysicsImpl(
        float playerVelocity, float opponentDistance,
        float movementAngleDegrees, float possessionConfidence,
        float turnIntensity, float playerX, float playerY,
        float oppX, float oppY, float oppVx, float oppVy,
        float leadTimeSec, float aggressionFactor, float[] outBuffer,
        float nearUnits, float proxUnits, float softUnits, float farUnits,
        float maxVelocity, float shieldBase, float shieldProx,
        float shieldSpeed, float shieldConf, float durationBase,
        float confFloor, float distGuard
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

    static float angDiffDeg(float a, float b) {
        float d = ((a - b) % 360f + 540f) % 360f - 180f;
        return Math.abs(d);
    }

    public static void main(String[] args) {
        float[] out = new float[10];
        // Live 640x288 geometry calibrated scales
        float near = 48f, prox = 110f, soft = 240f, far = 640f;
        float maxVel = 245.6f; // 701.8 * 0.35
        float sBase = 4f, sProx = 6f, sSpeed = 3f, sConf = 2f;
        float dBase = 45f, cFloor = 0.3f, dGuard = 0.5f;
        float lead = 0.10f, aggr = 1.35f;

        // T1: Burst reachability when turnIntensity == 0 (no passTargetId) on imminent closing tackler
        // Carrier stationary at (100,144), defender at (125,144) sprinting west at -140 px/s
        nativeAgilityPhysicsImpl(
            0f, 25f, 0f, 0.9f, 0f,
            100f, 144f, 125f, 144f, -140f, 0f,
            lead, aggr, out,
            near, prox, soft, far, maxVel, sBase, sProx, sSpeed, sConf, dBase, cFloor, dGuard
        );
        check("T1_burst_reachable_without_pass_target",
            out[5] > 0.5f && out[7] > 0.75f,
            String.format("shieldActive=%.2f threat=%.3f burstIntensity=%.3f (need >0.75)", out[5], out[8], out[7]));

        // T2: No 180-deg shieldAngle crossover flip when fast tackler crosses carrier within leadTimeSec
        // Carrier stationary at (100,144), defender at (110,144) EAST rushing WEST at -200 px/s
        // Defender is EAST (0 deg), so shieldAngle MUST stay WEST (~180 deg), NEVER flip to 0 deg!
        nativeAgilityPhysicsImpl(
            0f, 10f, 0f, 0.9f, 0f,
            100f, 144f, 110f, 144f, -200f, 0f,
            lead, aggr, out,
            near, prox, soft, far, maxVel, sBase, sProx, sSpeed, sConf, dBase, cFloor, dGuard
        );
        check("T2_no_crossover_shield_flip",
            angDiffDeg(out[3], 180f) < 15f && out[9] < 2f,
            String.format("shieldAngle=%.1f (expected ~180, old flips to 0), predictedDist=%.2f", out[3], out[9]));

        // T3: Perspective stretch preservation on stationary vertical matchup
        // Carrier (100,100), defender (100,140), raw dy=40, stretched opponentDistance=64 (1.6x)
        nativeAgilityPhysicsImpl(
            0f, 64f, 0f, 0.9f, 0f,
            100f, 100f, 100f, 140f, 0f, 0f,
            lead, aggr, out,
            near, prox, soft, far, maxVel, sBase, sProx, sSpeed, sConf, dBase, cFloor, dGuard
        );
        check("T3_perspective_stretch_preserved",
            Math.abs(out[9] - 64f) < 0.5f,
            String.format("predictedDist=%.2f (expected 64.0, old collapses to 40.0)", out[9]));

        // T4a: Head-on defender (0 deg) + forward movement (0 deg): escapeAngle must be forward-compatible (cos > 0)
        nativeAgilityPhysicsImpl(
            100f, 30f, 0f, 0.9f, 0f,
            100f, 144f, 130f, 144f, -80f, 0f,
            lead, aggr, out,
            near, prox, soft, far, maxVel, sBase, sProx, sSpeed, sConf, dBase, cFloor, dGuard
        );
        double cosHeadOn = Math.cos(Math.toRadians(out[6] - 0.0));
        check("T4a_head_on_escape_forward_compatible",
            cosHeadOn > 0.0 && angDiffDeg(out[6], 0f) >= 80f,
            String.format("escapeAngle=%.1f cos(escape-move)=%.3f (old is 115/245 deg -> cos=-0.42)", out[6], cosHeadOn));

        // T4b: Chasing defender behind-right (150 deg) + forward movement (0 deg): escape must NOT overshoot to +45 deg
        nativeAgilityPhysicsImpl(
            100f, 30f, 0f, 0.9f, 0f,
            100f, 144f, 100f - 25.98f, 144f + 15f, 100f, -57.7f,
            lead, aggr, out,
            near, prox, soft, far, maxVel, sBase, sProx, sSpeed, sConf, dBase, cFloor, dGuard
        );
        check("T4b_trailing_defender_no_overshoot",
            angDiffDeg(out[6], 0f) < 10f,
            String.format("escapeAngle=%.1f (expected ~0 deg, old overshoots to 45.4 deg)", out[6]));

        // T5: No58 same-side sign invariant across all 4 quadrants against defender at 0 deg
        float[] testAngles = {45f, 90f, 270f, 315f};
        boolean allSameSide = true;
        StringBuilder sb = new StringBuilder();
        for (float m : testAngles) {
            nativeAgilityPhysicsImpl(
                80f, 30f, m, 0.9f, 0.2f,
                100f, 144f, 130f, 144f, 0f, 0f,
                0.0f, aggr, out,
                near, prox, soft, far, maxVel, sBase, sProx, sSpeed, sConf, dBase, cFloor, dGuard
            );
            double sinMove = Math.sin(Math.toRadians(m));
            double sinEsc = Math.sin(Math.toRadians(out[6]));
            boolean ok = (sinMove * sinEsc) > 0.0;
            if (!ok) allSameSide = false;
            sb.append(String.format("m=%.0f->e=%.1f ", m, out[6]));
        }
        check("T5_no58_same_side_invariant", allSameSide, sb.toString().trim());

        // T6: Huge finite float & NaN/Inf telemetry safety (must produce 10 finite outputs, no NaN)
        nativeAgilityPhysicsImpl(
            Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN, Float.NaN,
            1e20f, -1e20f, -1e20f, 1e20f, 1e25f, -1e25f,
            Float.NaN, Float.NaN, out,
            near, prox, soft, far, maxVel, sBase, sProx, sSpeed, sConf, dBase, cFloor, dGuard
        );
        boolean allFinite = true;
        for (float v : out) if (!Float.isFinite(v)) allFinite = false;
        check("T6_extreme_finite_and_nan_safety", allFinite,
            String.format("out=[%.2f,%.2f,%.2f,%.1f,%.1f,%.1f,%.1f,%.2f,%.2f,%.1f]",
                out[0],out[1],out[2],out[3],out[4],out[5],out[6],out[7],out[8],out[9]));

        System.out.println("SUMMARY passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}
'''

with tempfile.TemporaryDirectory(prefix='agility-v5-test-') as tmp:
    t = Path(tmp)
    so = t / 'libagility.so'
    subprocess.run([
        cc, '-shared', '-fPIC', '-std=c11', '-Wall', '-Wextra', '-Werror', '-Wno-unused-parameter',
        f'-I{java_home / "include"}', f'-I{java_home / "include/linux"}', f'-I{cpp_dir}',
        str(c_file), '-lm', '-o', str(so)
    ], check=True)
    (t / 'NativeBridge.java').write_text(java_src)
    subprocess.run(['javac', '-d', str(t), str(t / 'NativeBridge.java')], check=True)
    res = subprocess.run(['java', '-Xcheck:jni', f'-Dtest.lib={so}', '-cp', str(t), 'com.assistant.NativeBridge'])
    sys.exit(res.returncode)
