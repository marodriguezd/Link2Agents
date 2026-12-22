package com.marodriguezd.enlace.executor;

// The Shizuku user service: code of this interface runs with shell
// identity (uid 2000) in a process started by the Shizuku server.
// exec() returns a JSON string: {"exit":int,"out":String,"err":String,
// "timeout":boolean} — a string keeps the AIDL surface minimal.
interface IShellService {
    String exec(in String[] argv, int timeoutMs) = 1;
    void destroy() = 16777114;
}
