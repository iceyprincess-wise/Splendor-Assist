package com.assistant;

// Phase 1 foundation: the AIDL for the shell UserService. The service
// runs in a separate process as shell (uid 2000); this interface is the
// only bridge between the app process and that process.
//
// Exit codes: 0 = command exited 0; any other value = the command's own
// exit code; -1 = service-side failure (reason in stderr); -2 = timed
// out (process killed, stderr carries "TIMEOUT ...").
// Output is capped at 64KB per stream by the service — callers must not
// run commands that dump unbounded output (use head/grep in the command).
//
// AIDL RULE (CI-proven 2026-11-28, :app:compileReleaseAidl, run
// 46169740305): `String` can only be an `in` parameter — `out String`
// is rejected by the aidl tool ("'stdout' can't be an out parameter
// because String can only be an in parameter"). stdout/stderr are
// therefore `out String[]` single-element arrays: the service writes
// element [0] and the generated Proxy reads it back into the caller's
// array. Verified with the aidl tool (build-tools 34.0.0): it compiles,
// and the generated Stub is runCommand(String[], long, String[],
// String[]) — exactly the signature ShellUserService and
// ShizukuShellExecutor already use, so no Kotlin change is needed.
interface IShellService {
    int runCommand(in String[] argv, long timeoutMs, out String[] stdout, out String[] stderr);
}
