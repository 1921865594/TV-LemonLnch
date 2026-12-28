package com.LemonLnch.system;

import android.os.Build;
import android.text.TextUtils;

import com.weekd.miracastreceiver.util.AppLog;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

/** Root/ADB-like bridge. The APK only uses it when su is available. */
public final class RootShell {
    private RootShell() {}

    public static final class Result {
        public final int code;
        public final String output;
        public final String error;
        Result(int code, String output, String error) {
            this.code = code;
            this.output = output == null ? "" : output;
            this.error = error == null ? "" : error;
        }
        public boolean ok() { return code == 0; }
    }

    public static boolean isRootAvailable() {
        Result r = exec("id");
        boolean available = r.ok() && r.output.contains("uid=0");
        AppLog.i("RootShell availability=%s exitCode=%d", available, r.code);
        return available;
    }

    public static Result exec(String command) {
        return exec(command, 3500);
    }

    public static Result exec(String command, long timeoutMs) {
        if (TextUtils.isEmpty(command)) {
            AppLog.w("RootShell rejected an empty command");
            return new Result(-1, "", "empty command");
        }
        AppLog.d("RootShell command started timeoutMs=%d command=%s", timeoutMs,
                command.length() > 240 ? command.substring(0, 240) + "…" : command);
        Process p = null;
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        try {
            p = new ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(false)
                    .start();
            final Process process = p;
            Thread outReader = new Thread(() -> read(process.getInputStream(), out), "root-out");
            Thread errReader = new Thread(() -> read(process.getErrorStream(), err), "root-err");
            outReader.start();
            errReader.start();
            if (!p.waitFor(Math.max(1000, timeoutMs), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                AppLog.w("RootShell command timed out; output=%s error=%s",
                        out.toString().substring(0, Math.min(600, out.length())),
                        err.toString().substring(0, Math.min(600, err.length())));
                return new Result(-2, out.toString(), "timeout\n" + err);
            }
            outReader.join(200);
            errReader.join(200);
            Result result = new Result(p.exitValue(), out.toString(), err.toString());
            if (result.ok()) {
                AppLog.d("RootShell command completed code=%d output=%s", result.code,
                        result.output.substring(0, Math.min(600, result.output.length())));
            } else {
                AppLog.w("RootShell command failed code=%d output=%s error=%s", result.code,
                        result.output.substring(0, Math.min(600, result.output.length())),
                        result.error.substring(0, Math.min(600, result.error.length())));
            }
            return result;
        } catch (Exception e) {
            AppLog.e(e, "RootShell command execution failed");
            return new Result(-3, out.toString(), e.toString());
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static void read(java.io.InputStream in, StringBuilder target) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in))) {
            String line;
            while ((line = reader.readLine()) != null) target.append(line).append('\n');
        } catch (Exception error) {
            AppLog.w(error, "RootShell output stream reader failed");
        }
    }

    public static void configureNonSdkAccess() {
        if (Build.VERSION.SDK_INT == 28) {
            exec("settings put global hidden_api_policy_pre_p_apps 1; " +
                    "settings put global hidden_api_policy_p_apps 1");
        } else if (Build.VERSION.SDK_INT >= 29) {
            exec("settings put global hidden_api_policy 1");
        }
    }
}
