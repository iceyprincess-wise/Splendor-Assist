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
interface IShellService {
    int runCommand(in String[] argv, long timeoutMs, out String stdout, out String stderr);
}
