package net.localgateway.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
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
    private native String nativeOnCallEvent(String json);
    private native String nativeTakeCallCommands();
    private native int nativeReportCallCommand(String cmdId, boolean ok, String detail);
    private native int nativeSetPhoneState(String json);
    private native String nativeListCalls(int limit, int offset);

    private static final class Resp {
        final int code;
        final String body;
        Resp(int code, String body) { this.code = code; this.body = body; }
    }

    private static Resp http(String method, int port, String path, String body, String user, String pass) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(5000);
        c.setReadTimeout(10000);
        String auth = Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
        c.setRequestProperty("Authorization", "Basic " + auth);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
        c.disconnect();
        return new Resp(code, text);
    }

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
            check(b.nativeListCalls(5, 0).contains("\"total\":0"), "listCalls while stopped");
            check(b.nativeTakeCallCommands().equals("[]"), "takeCallCommands while stopped");
            check(b.nativeOnCallEvent("{}") == null, "onCallEvent while stopped should be null");
            check(b.nativeReportCallCommand("id", true, "") == -1, "reportCallCommand while stopped should fail");
            check(b.nativeSetPhoneState("{}") == -1, "setPhoneState while stopped should fail");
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

            // ---- 4. Calls over JNI (live events, phone state, call-log dedup) ----
            check(b.nativeSetPhoneState("{\"defaultDialer\":false,\"canPlaceCalls\":false,\"canAnswerCalls\":false,\"canReadCallLog\":false}") == 0,
                "setPhoneState failed");
            check(b.nativeStatusJson().contains("\"default_dialer\":false"), "telephony block missing: " + b.nativeStatusJson());
            String ringId = b.nativeOnCallEvent("{\"direction\":\"in\",\"peer\":\"+15550001111\",\"state\":\"ringing\",\"simSlot\":0}");
            check(ringId != null && !ringId.isEmpty(), "onCallEvent(ringing) returned null");
            String calls = b.nativeListCalls(10, 0);
            check(calls.contains("\"total\":1"), "expected 1 call: " + calls);
            check(calls.contains("+15550001111"), "call peer missing: " + calls);
            check(calls.contains("\"state\":\"ringing\""), "call state missing: " + calls);
            check(b.nativeStatusJson().contains("\"calls_live\":1"), "calls_live missing: " + b.nativeStatusJson());
            // Merge an active update by Rust id.
            String actId = b.nativeOnCallEvent("{\"id\":\"" + ringId + "\",\"state\":\"active\",\"muted\":true}");
            check(ringId.equals(actId), "call update should keep the Rust id");
            check(b.nativeListCalls(10, 0).contains("\"state\":\"active\""), "call not active: " + b.nativeListCalls(10, 0));
            // Call-log rows are deduplicated by provider id.
            String logRow = "{\"source\":\"call_log\",\"direction\":\"in\",\"peer\":\"+15550002222\",\"state\":\"missed\","
                + "\"timestampMs\":1700000000000,\"providerId\":42,\"simSlot\":0}";
            String logId1 = b.nativeOnCallEvent(logRow);
            String logId2 = b.nativeOnCallEvent(logRow);
            check(logId1 != null && logId1.equals(logId2), "call-log dedup failed: " + logId1 + " vs " + logId2);
            check(b.nativeListCalls(10, 0).contains("\"total\":2"), "expected 2 calls after call-log import: " + b.nativeListCalls(10, 0));
            System.out.println("OK: call events + phone state + call-log dedup over JNI");

            // ---- 5. Calls end-to-end: HTTP API <-> command queue <-> JNI ----
            check(b.nativeStop() == 0, "nativeStop failed");
            check(!b.nativeIsRunning(), "gateway still running after stop");
            check(b.nativeStatusJson().contains("\"running\":false"), "status after stop");
            int plainPort = freePort();
            String plainConfig = config.replace("\"port\":" + port + ",", "\"port\":" + plainPort + ",")
                .replace("\"tls_enabled\":true", "\"tls_enabled\":false");
            check(b.nativeStart(plainConfig) == 0, "nativeStart (plain) failed");
            String user = "user-jnitest1";
            String pass = "pw-jnitest-123";
            check(b.nativeSetPhoneState("{\"defaultDialer\":false,\"canPlaceCalls\":true,\"canAnswerCalls\":true,\"canReadCallLog\":true}") == 0,
                "setPhoneState failed");
            Resp emerg = http("POST", plainPort, "/api/v1/calls", "{\"to\":\"911\"}", user, pass);
            check(emerg.code == 400 && emerg.body.contains("emergency_number_forbidden"), "emergency call not rejected: " + emerg.code + " " + emerg.body);
            Resp mmi = http("POST", plainPort, "/api/v1/calls", "{\"to\":\"*#06#\"}", user, pass);
            check(mmi.code == 400 && mmi.body.contains("invalid_destination"), "MMI code not rejected: " + mmi.code + " " + mmi.body);
            Resp placed = http("POST", plainPort, "/api/v1/calls", "{\"to\":\"+15550003333\",\"simSlot\":0}", user, pass);
            check(placed.code == 202, "place call failed: " + placed.code + " " + placed.body);
            String placeId = placed.body.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
            String cmdsJson = b.nativeTakeCallCommands();
            check(cmdsJson.contains("\"action\":\"place\"") && cmdsJson.contains(placeId) && cmdsJson.contains("+15550003333"),
                "place command not queued: " + cmdsJson);
            check(b.nativeTakeCallCommands().equals("[]"), "commands must be at-most-once: " + b.nativeTakeCallCommands());
            String placeCmdId = cmdsJson.replaceAll(".*?\"id\":\"([^\"]+)\",\"call_id\":\"" + placeId + "\".*", "$1");
            check(b.nativeReportCallCommand(placeCmdId, true, "placed") == 0, "reportCallCommand(place) failed");
            check(b.nativeListCalls(10, 0).contains("\"state\":\"dialing\""), "call not dialing: " + b.nativeListCalls(10, 0));
            // Not default dialer: hold/route/dtmf are refused with 409.
            Resp refuse = http("POST", plainPort, "/api/v1/calls/" + placeId + "/dtmf", "{\"digits\":\"1\"}", user, pass);
            check(refuse.code == 409 && refuse.body.contains("default_dialer_required"), "non-default dialer dtmf should be refused: " + refuse.code + " " + refuse.body);
            String callId = b.nativeOnCallEvent("{\"id\":\"" + placeId + "\",\"direction\":\"out\",\"peer\":\"+15550003333\",\"state\":\"active\"}");
            check(placeId.equals(callId), "active event for placed call returned " + callId);
            check(b.nativeStatusJson().contains("\"calls_outbound\":1"), "calls_outbound missing: " + b.nativeStatusJson());
            Resp hang = http("POST", plainPort, "/api/v1/calls/" + placeId + "/hangup", "{}", user, pass);
            check(hang.code == 202, "hangup failed: " + hang.code + " " + hang.body);
            String hangCmds = b.nativeTakeCallCommands();
            check(hangCmds.contains("\"action\":\"hangup\"") && hangCmds.contains(placeId), "hangup command missing: " + hangCmds);
            String hangCmdId = hangCmds.replaceAll(".*?\"id\":\"([^\"]+)\".*", "$1");
            check(b.nativeReportCallCommand(hangCmdId, true, "ended") == 0, "reportCallCommand(hangup) failed");
            b.nativeOnCallEvent("{\"id\":\"" + placeId + "\",\"state\":\"ended\",\"disconnectCause\":\"local_hangup\"}");
            String ended = b.nativeListCalls(10, 0);
            check(ended.contains("\"state\":\"ended\""), "call not ended: " + ended);
            check(b.nativeStatusJson().contains("\"calls_live\":0"), "calls_live should be 0: " + b.nativeStatusJson());
            // Inbound reject through the API: accepted when not default dialer.
            Resp injected = http("POST", plainPort, "/api/v1/dev/inject-call", "{\"from\":\"+15550004444\"}", user, pass);
            check(injected.code == 404, "dev inject must be disabled when simulate=false: " + injected.code);
            String ring2 = b.nativeOnCallEvent("{\"direction\":\"in\",\"peer\":\"+15550004444\",\"state\":\"ringing\",\"simSlot\":0}");
            check(ring2 != null, "second inbound ring failed");
            Resp reject = http("POST", plainPort, "/api/v1/calls/" + ring2 + "/reject", "{}", user, pass);
            check(reject.code == 202, "reject failed: " + reject.code + " " + reject.body);
            String rejCmds = b.nativeTakeCallCommands();
            check(rejCmds.contains("\"action\":\"reject\"") && rejCmds.contains(ring2), "reject command missing: " + rejCmds);
            String rejCmdId = rejCmds.replaceAll(".*?\"id\":\"([^\"]+)\".*", "$1");
            check(b.nativeReportCallCommand(rejCmdId, true, "rejected") == 0, "reportCallCommand(reject) failed");
            check(b.nativeListCalls(10, 0).contains("\"state\":\"rejected\""), "call not rejected: " + b.nativeListCalls(10, 0));
            Resp cmdsResp = http("GET", plainPort, "/api/v1/calls/commands?callId=" + ring2, null, user, pass);
            check(cmdsResp.code == 200 && cmdsResp.body.contains("\"state\":\"done\""), "commands listing failed: " + cmdsResp.code + " " + cmdsResp.body);
            System.out.println("OK: calls end-to-end (HTTP API <-> JNI command queue)");
            System.out.println("OK: all 19 JNI exports exercised");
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
