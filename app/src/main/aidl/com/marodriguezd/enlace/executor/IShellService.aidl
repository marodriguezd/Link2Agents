package com.marodriguezd.enlace.executor;

import android.os.ParcelFileDescriptor;

// The Shizuku user service: code of this interface runs with shell
// identity (uid 2000) in a process started by the Shizuku server.
// exec() returns a JSON string: {"exit":int,"out":String,"err":String,
// "timeout":boolean} — a string keeps the AIDL surface minimal.
interface IShellService {
    String exec(in String[] argv, int timeoutMs) = 1;
    // Copies the given file (an fd to the app's private inbox,
    // which the shell identity cannot read directly) into the
    // staging area /data/local/tmp/enlace/ — the only place
    // `pm install` accepts files from, and the shell-side source
    // push_batch delivers from. Returns the staged absolute path,
    // or "" on error. Found on device 22 dic 2026: pm refuses
    // app-private and sdcard paths ("Consider using a file under
    // /data/local/tmp/"). Named stageApk until 29 dic 2026, when
    // push_batch generalized it to any file; the transaction
    // code is unchanged.
    String stageFile(in ParcelFileDescriptor fd, String name) = 2;
    // Reads up to `length` bytes of the file at `path` (absolute,
    // already validated by the app side) starting at `offset`,
    // with shell identity — the read half of the file channel:
    // shared storage (incl. other apps' Android/data dirs) is
    // readable by shell but not by the app process. Returns an
    // empty array at EOF or on any error; the caller knows the
    // exact size from its preflight stat and treats a short read
    // as a failure. Added for fetch_batch (29 Dec 2026).
    byte[] readChunk(String path, long offset, int length) = 3;
    void destroy() = 16777114;
}
