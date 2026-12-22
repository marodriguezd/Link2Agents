package com.marodriguezd.enlace.executor;

import android.os.ParcelFileDescriptor;

// The Shizuku user service: code of this interface runs with shell
// identity (uid 2000) in a process started by the Shizuku server.
// exec() returns a JSON string: {"exit":int,"out":String,"err":String,
// "timeout":boolean} — a string keeps the AIDL surface minimal.
interface IShellService {
    String exec(in String[] argv, int timeoutMs) = 1;
    // Copies the given APK (an fd to the app's private inbox, which
    // the shell identity cannot read directly) into the staging area
    // /data/local/tmp/enlace/ — the only place `pm install` accepts
    // files from. Returns the staged absolute path, or "" on error.
    // Found on device 22 dic 2026: pm refuses app-private and sdcard
    // paths ("Consider using a file under /data/local/tmp/").
    String stageApk(in ParcelFileDescriptor fd, String name) = 2;
    void destroy() = 16777114;
}
