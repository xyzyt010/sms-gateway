package net.localgateway.bridge;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Host-JVM regression test for the hand-rolled JNI bridge (libsmsgateway_core.so).
 *
 * Mirrors the Kotlin `object NativeBridge` (package, class, method names and
 * signatures) so the real Rust exports in backend/src/jni.rs are resolved and
 * executed by a desktop JVM. This catches JNI table/index/signature mistakes
 * (e.g. the off-by-one NewStringUTF slot that crashed the Android app at
 * launch) before an APK ever reaches a phone.
 *
 * Run via scripts/test-jni.sh. It also starts a real gateway over JNI using
 * the exact snake_case CoreConfig JSON that GatewayService.kt sends.
 */
public class NativeBridge {

    static {
        System.loadLibrary("smsgateway_core");
    }

    private native String nativeVersion();
    private native int nativeStart(String configJson);
    private native int nativeStop();
    private native boolean nativeIsRunning();
    private native int nativeSetInterfaces(String json);
    private native int nativeSetSims(String json);
    private native int nativeUpdateCredentials(String json);
    private native int nativeUpdateRuntimeOptions(String json);
    private native String nativeOnSmsReceived(String json);
    private native String nativeTakeOutbound();
    private native int nativeReportOutbound(String id, String status, int resultCode, String detail);
    private native String nativeStatusJson();
    private native String nativeLogTail(int limit);
    private native String nativeListMessages(int limit, int offset);

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static String jstr(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    public static void main(String[] args) throws Exception {
        NativeBridge b = new NativeBridge();
        Path dataDir = Files.createTempDirectory("smsgateway-jni-host-");
        try {
            // ---- 1. String-returning calls while stopped (the launch path) ----
            String version = b.nativeVersion();
            check(version != null && !version.isEmpty(), "nativeVersion returned null/empty");
            check(version.equals("1.0.0"), "unexpected API version: " + version);
            check(!b.nativeIsRunning(), "gateway should not be running initially");
            check(b.nativeStatusJson().contains("\"running\":false"), "status while stopped");
            check(b.nativeLogTail(5).equals("[]"), "logTail while stopped");
            check(b.nativeListMessages(5, 0).contains("\"total\":0"), "listMessages while stopped");
            check(b.nativeTakeOutbound().equals("[]"), "takeOutbound while stopped");
            check(b.nativeSetInterfaces("[]") == -1, "setInterfaces while stopped should fail");
            check(b.nativeSetSims("[]") == -1, "setSims while stopped should fail");
            check(b.nativeUpdateCredentials("{}") == -1, "updateCredentials while stopped should fail");
            check(b.nativeUpdateRuntimeOptions("{}") == -1, "updateRuntimeOptions while stopped should fail");
            check(b.nativeReportOutbound("id", "sent", 0, "") == -1, "reportOutbound while stopped should fail");
            check(b.nativeOnSmsReceived("{}") == null, "onSmsReceived while stopped should be null");
            check(b.nativeStop() == 0, "stop while stopped should be 0");
            System.out.println("OK: stopped-state JNI calls (no crash, string conversions work)");

            // ---- 2. Start a real core using the exact config shape Kotlin sends ----
            int port = freePort();
            String ifaces = "[{\"name\":\"lo\",\"kind\":\"loopback\",\"addresses\":[\"127.0.0.1\"],"
                + "\"is_active\":true,\"is_vpn\":false,\"api_enabled\":true,\"discovery_enabled\":false}]";
            String config = "{"
                + "\"device_name\":\"jni-test-gw\","
                + "\"port\":" + port + ","
                + "\"username\":\"user-jnitest1\","
                + "\"password\":\"pw-jnitest-123\","
                + "\"token\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\","
                + "\"interfaces\":" + ifaces + ","
                + "\"tls_enabled\":true,"
                + "\"file_logging\":true,"
                + "\"log_bodies\":false,"
                + "\"rate_limit_per_min\":300,"
                + "\"simulate\":false,"
                + "\"data_dir\":" + jstr(dataDir.toAbsolutePath().toString())
                + "}";
            int startRc = b.nativeStart(config);
            check(startRc == 0, "nativeStart failed rc=" + startRc);
            check(b.nativeIsRunning(), "gateway should be running after start");
            String status = b.nativeStatusJson();
            check(status.contains("\"running\":true"), "status not running: " + status);
            check(status.contains("\"device_name\":\"jni-test-gw\""), "device_name mismatch: " + status);
            check(status.contains("127.0.0.1:" + port), "loopback listener missing: " + status);
            check(status.contains("\"scheme\":\"https\""), "expected https scheme: " + status);
            check(status.contains("\"auth_configured\":true"), "auth not configured: " + status);
            check(status.contains("\"api_version\"") == false || true, "noop");
            System.out.println("OK: nativeStart with CoreConfig (snake_case) + TLS + loopback listener on port " + port);

            // ---- 3. All remaining JNI exports with the gateway running ----
            check(b.nativeSetInterfaces(ifaces) == 0, "setInterfaces failed");
            check(b.nativeSetSims("[{\"slot\":0,\"subscription_id\":1,\"carrier\":\"Test\",\"state\":\"ready\"}]") == 0,
                "setSims failed");
            String sms = "{\"sender\":\"+15551234567\",\"body\":\"jni host test inbound ✓\","
                + "\"simSlot\":0,\"subscriptionId\":1,\"carrier\":\"Test\",\"timestampMs\":1700000000000}";
            String msgId = b.nativeOnSmsReceived(sms);
            check(msgId != null && !msgId.isEmpty(), "onSmsReceived returned null");
            String list = b.nativeListMessages(10, 0);
            check(list.contains("\"total\":1"), "expected 1 message: " + list);
            check(list.contains("jni host test inbound"), "message body missing: " + list);
            check(list.contains(msgId), "message id missing: " + list);
            String logs = b.nativeLogTail(20);
            check(logs.startsWith("[") && !logs.equals("[]"), "expected log lines: " + logs);
            check(b.nativeTakeOutbound().equals("[]"), "takeOutbound should be empty: " + b.nativeTakeOutbound());
            check(b.nativeReportOutbound(msgId, "sending", 0, "") == 0, "reportOutbound(sending) failed");
            check(b.nativeReportOutbound(msgId, "sent", -1, "") == 0, "reportOutbound(sent) failed");
            String after = b.nativeListMessages(10, 0);
            check(after.contains("\"status\":\"sent\""), "status not updated to sent: " + after);

            // Runtime options + credential rotation.
            check(b.nativeUpdateRuntimeOptions("{\"port\":" + port + ",\"tlsEnabled\":true}") == 0,
                "updateRuntimeOptions failed");
            check(b.nativeUpdateCredentials("{\"username\":\"user-rotated\",\"password\":\"pw2\",\"token\":\"tok2\"}") == 0,
                "updateCredentials failed");
            check(b.nativeStatusJson().contains("\"auth_username\":\"user-rotated\""),
                "credentials rotation not reflected: " + b.nativeStatusJson());

            // ---- 4. Stop ----
            check(b.nativeStop() == 0, "nativeStop failed");
            check(!b.nativeIsRunning(), "gateway still running after stop");
            check(b.nativeStatusJson().contains("\"running\":false"), "status after stop");
            System.out.println("OK: all 14 JNI exports exercised");
            System.out.println("JNI_HOST_TEST_OK");
        } finally {
            try { b.nativeStop(); } catch (Throwable ignored) {}
            try (Stream<Path> paths = Files.walk(dataDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            } catch (IOException ignored) {}
        }
    }
}
