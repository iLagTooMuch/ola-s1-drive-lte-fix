package com.custom.driveltefix;

import android.util.Xml;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

/**
 * Inspects Drive_Mode_LTE_Disable state, checks broadcast safety guards, applies FEATURE_OFF,
 * fires com.olaelectric.configUpdated, and verifies read-back values in JSON and SharedPrefs.
 */
public final class DriveLteFixManager {

    public enum Status {
        SUCCESS,
        NEEDS_OVERRIDE,
        ERROR
    }

    public static final class FixResult {
        public final Status status;
        public final String message;

        private FixResult(Status status, String message) {
            this.status = status;
            this.message = message;
        }

        public static FixResult success(String message) {
            return new FixResult(Status.SUCCESS, message);
        }

        public static FixResult needsOverride(String message) {
            return new FixResult(Status.NEEDS_OVERRIDE, message);
        }

        public static FixResult error(String message) {
            return new FixResult(Status.ERROR, message);
        }
    }

    private static final String DATA_CFG_PATH = "/data/ola/config/som_service_config.json";
    private static final String VENDOR_CFG_PATH = "/vendor/etc/config/som_service_config.json";
    private static final String SHARED_PREF_PATH =
            "/data/data/com.olaelectric.connectivityservice/shared_prefs/com.olaelectric.connectivityservice.xml";
    private static final String KEY_DRIVE_LTE = "Drive_Mode_LTE_Disable";
    private static final String KEY_PREF_LTE = "com.olaelectric.connectivityservice.LTE_FLAG";

    private static final String PRECHECK_SCRIPT =
            "#!/system/bin/sh\n"
                    + "trap 'rm -f /data/local/tmp/dlf.sh' EXIT\n"
                    + "echo \"===UID===\"\n"
                    + "id 2>&1\n"
                    + "echo \"===SRC===\"\n"
                    + "if [ -f " + DATA_CFG_PATH + " ]; then\n"
                    + "  echo \"DATA\"\n"
                    + "  cat " + DATA_CFG_PATH + " 2>&1\n"
                    + "elif [ -f " + VENDOR_CFG_PATH + " ]; then\n"
                    + "  echo \"VENDOR\"\n"
                    + "  cat " + VENDOR_CFG_PATH + " 2>&1\n"
                    + "else\n"
                    + "  echo \"MISSING\"\n"
                    + "fi\n"
                    + "echo \"===PREF===\"\n"
                    + "if [ -f " + SHARED_PREF_PATH + " ]; then\n"
                    + "  cat " + SHARED_PREF_PATH + " 2>&1\n"
                    + "else\n"
                    + "  echo \"MISSING_PREF\"\n"
                    + "fi\n"
                    + "echo \"===END===\"\n";

    private static final String APPLY_AND_VERIFY_SCRIPT =
            "#!/system/bin/sh\n"
                    + "trap 'rm -f /data/local/tmp/dlf.sh' EXIT\n"
                    + "if [ ! -f " + DATA_CFG_PATH + " ]; then\n"
                    + "  if [ ! -f " + VENDOR_CFG_PATH + " ]; then\n"
                    + "    echo \"ERR_STEP=missing_vendor_json\"\n"
                    + "    exit 0\n"
                    + "  fi\n"
                    + "  mkdir -p /data/ola/config 2>&1 || { echo \"ERR_STEP=mkdir_failed\"; exit 0; }\n"
                    + "  cp " + VENDOR_CFG_PATH + " " + DATA_CFG_PATH + " 2>&1 || { echo \"ERR_STEP=copy_vendor_failed\"; exit 0; }\n"
                    + "fi\n"
                    + "if [ ! -f " + DATA_CFG_PATH + ".bak ]; then\n"
                    + "  cp " + DATA_CFG_PATH + " " + DATA_CFG_PATH + ".bak 2>&1 || { echo \"ERR_STEP=backup_failed\"; exit 0; }\n"
                    + "fi\n"
                    + "if grep -q '\"Drive_Mode_LTE_Disable\"' " + DATA_CFG_PATH + "; then\n"
                    + "  sed -i 's/\\(\"Drive_Mode_LTE_Disable\"[[:space:]]*:[[:space:]]*\\)\"[^\"]*\"/\\1\"FEATURE_OFF\"/g' "
                    + DATA_CFG_PATH + " 2>&1 || { echo \"ERR_STEP=sed_replace_failed\"; exit 0; }\n"
                    + "else\n"
                    + "  sed -i 's/\\(\"connectivity_service\"[[:space:]]*:[[:space:]]*{\\)/\\1\"Drive_Mode_LTE_Disable\":\"FEATURE_OFF\",/' "
                    + DATA_CFG_PATH + " 2>&1 || { echo \"ERR_STEP=sed_insert_failed\"; exit 0; }\n"
                    + "fi\n"
                    + "chmod 644 " + DATA_CFG_PATH + " 2>&1 || { echo \"ERR_STEP=chmod_failed\"; exit 0; }\n"
                    + "if ! pidof com.olaelectric.connectivityservice >/dev/null 2>&1; then\n"
                    + "  am startservice -n com.olaelectric.connectivityservice/.SystemSettings >/dev/null 2>&1\n"
                    + "  sleep 1\n"
                    + "fi\n"
                    + "echo \"===BCAST===\"\n"
                    + "am broadcast -a com.olaelectric.configUpdated -p com.olaelectric.connectivityservice 2>&1\n"
                    + "echo \"BCAST_RC=$?\"\n"
                    + "sleep 2\n"
                    + "echo \"===VERIFY_JSON===\"\n"
                    + "cat " + DATA_CFG_PATH + " 2>&1\n"
                    + "echo \"===VERIFY_PREF===\"\n"
                    + "if [ -f " + SHARED_PREF_PATH + " ]; then\n"
                    + "  cat " + SHARED_PREF_PATH + " 2>&1\n"
                    + "else\n"
                    + "  echo \"MISSING_PREF\"\n"
                    + "fi\n"
                    + "echo \"===END===\"\n";

    private final WifiCanRpcClient rpc = new WifiCanRpcClient();

    public FixResult run(boolean overrideGuards) {
        try {
            if (!overrideGuards) {
                FixResult guardCheck = checkPreconditions();
                if (guardCheck != null) {
                    return guardCheck;
                }
            }
            return applyAndVerify();
        } catch (Exception e) {
            return FixResult.error("ERROR: " + e.getMessage());
        }
    }

    private FixResult checkPreconditions() throws Exception {
        WifiCanRpcClient.RpcResponse resp = rpc.executeShellScript(PRECHECK_SCRIPT, 12);
        if (resp.status == WifiCanRpcClient.RESP_FAIL) {
            return FixResult.error("ERROR: Pre-check returned RESP_FAIL (" + resp.host + "):\n"
                    + resp.statusMsg);
        }

        String out = resp.statusMsg;
        String uidText = extractSection(out, "===UID===", "===SRC===");
        if (uidText == null || !uidText.contains("uid=0")) {
            return FixResult.error("ERROR: diagnostics_server did not give root shell access.\n"
                    + "Host: " + resp.host + "\n"
                    + "id output: " + (uidText == null ? out : uidText));
        }

        String srcSection = extractSection(out, "===SRC===", "===PREF===");
        if (srcSection == null || srcSection.trim().isEmpty()) {
            return FixResult.error("ERROR: Unexpected empty response when reading config JSON.\n"
                    + "Raw output:\n" + out);
        }

        int nl = srcSection.indexOf('\n');
        String srcTag = nl >= 0 ? srcSection.substring(0, nl).trim() : srcSection.trim();
        String jsonRaw = nl >= 0 ? srcSection.substring(nl + 1).trim() : "";

        if ("MISSING".equals(srcTag)) {
            return FixResult.error("ERROR: Neither " + DATA_CFG_PATH + " nor "
                    + VENDOR_CFG_PATH + " exists on the scooter.");
        }

        JSONObject rootJson;
        try {
            rootJson = new JSONObject(jsonRaw);
        } catch (Exception je) {
            return FixResult.error("ERROR: Failed to parse config JSON from " + srcTag + ": "
                    + je.getMessage() + "\nSnippet: " + truncate(jsonRaw, 300));
        }

        JSONObject conn = rootJson.optJSONObject("connectivity_service");
        if (conn == null) {
            return FixResult.error("ERROR: Missing \"connectivity_service\" section in "
                    + srcTag + " som_service_config.json.");
        }

        String band3Action = conn.has("Band3_Action") ? String.valueOf(conn.opt("Band3_Action")) : "<missing>";
        String jioGain = conn.has("JioBands_dBGain") ? String.valueOf(conn.opt("JioBands_dBGain")) : "<missing>";
        Object cfunCloudObj = conn.has("Activate_CFUN0_From_Cloud") ? conn.opt("Activate_CFUN0_From_Cloud") : null;
        String currentDriveDisable = conn.has(KEY_DRIVE_LTE) ? String.valueOf(conn.opt(KEY_DRIVE_LTE)) : "<missing>";

        String prefSection = extractSection(out, "===PREF===", "===END===");
        String currentPref = parseLtePref(prefSection);

        List<String> warnings = new ArrayList<>();
        if (!"no_action".equals(band3Action)) {
            warnings.add("- Band3_Action = \"" + band3Action + "\" (expected \"no_action\"). "
                    + "Warning: broadcasting configUpdated calls setBand3Toggle(), which runs REBOOT after 2 seconds.");
        }
        if (!"no_action".equals(jioGain)) {
            warnings.add("- JioBands_dBGain = \"" + jioGain + "\" (expected \"no_action\"). "
                    + "Warning: broadcasting configUpdated will write RF NV band gains.");
        }
        if (!Boolean.FALSE.equals(cfunCloudObj)) {
            warnings.add("- Activate_CFUN0_From_Cloud = "
                    + (cfunCloudObj == null ? "<missing>" : String.valueOf(cfunCloudObj))
                    + " (expected false). Warning: broadcasting configUpdated can disable SIM via AT+CFUN=0 for CFUN_Exit_Timer seconds.");
        }

        if (!warnings.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("WARNING: Broadcast safety guards do not match default values!\n\n");
            for (String w : warnings) {
                sb.append(w).append("\n");
            }
            sb.append("\nCurrent state:\n");
            sb.append("- Config source: ").append("DATA".equals(srcTag) ? DATA_CFG_PATH : VENDOR_CFG_PATH).append("\n");
            sb.append("- ").append(KEY_DRIVE_LTE).append(" (JSON): ").append(currentDriveDisable).append("\n");
            sb.append("- SharedPrefs LTE_FLAG: ").append(currentPref).append("\n\n");
            sb.append("Stopped before applying changes. Tap \"Override & Apply Anyway\" only if you accept those side effects.");
            return FixResult.needsOverride(sb.toString());
        }

        return null;
    }

    private FixResult applyAndVerify() throws Exception {
        WifiCanRpcClient.RpcResponse resp = rpc.executeShellScript(APPLY_AND_VERIFY_SCRIPT, 20);
        if (resp.status == WifiCanRpcClient.RESP_FAIL) {
            return FixResult.error("ERROR: Apply command returned RESP_FAIL (" + resp.host + "):\n"
                    + resp.statusMsg);
        }

        String out = resp.statusMsg;
        if (out.contains("ERR_STEP=")) {
            return FixResult.error("ERROR: Shell update step failed:\n" + out);
        }

        String bcastSection = extractSection(out, "===BCAST===", "===VERIFY_JSON===");
        String jsonRaw = extractSection(out, "===VERIFY_JSON===", "===VERIFY_PREF===");
        String prefRaw = extractSection(out, "===VERIFY_PREF===", "===END===");

        if (bcastSection == null || !bcastSection.contains("BCAST_RC=0")) {
            return FixResult.error("ERROR: Failed to send configUpdated broadcast.\n"
                    + (bcastSection == null ? out : bcastSection));
        }

        String readBackJsonVal;
        try {
            JSONObject verifyRoot = new JSONObject(jsonRaw == null ? "" : jsonRaw.trim());
            JSONObject verifyConn = verifyRoot.optJSONObject("connectivity_service");
            if (verifyConn == null || !verifyConn.has(KEY_DRIVE_LTE)) {
                return FixResult.error("ERROR: Read-back JSON is missing connectivity_service."
                        + KEY_DRIVE_LTE + ".\nRaw JSON snippet: " + truncate(jsonRaw, 300));
            }
            readBackJsonVal = verifyConn.getString(KEY_DRIVE_LTE);
        } catch (Exception je) {
            return FixResult.error("ERROR: Failed to parse read-back JSON (" + je.getMessage() + ").\n"
                    + "Output snippet: " + truncate(jsonRaw, 300));
        }

        String readBackPrefVal = parseLtePref(prefRaw);

        if (!"FEATURE_OFF".equals(readBackJsonVal) || !"FEATURE_OFF".equals(readBackPrefVal)) {
            return FixResult.error("ERROR: Verification failed — updated values did not both read back FEATURE_OFF.\n\n"
                    + "Read-back values:\n"
                    + "- " + DATA_CFG_PATH + " -> \"" + readBackJsonVal + "\"\n"
                    + "- SharedPrefs (" + KEY_PREF_LTE + ") -> \"" + readBackPrefVal + "\"\n\n"
                    + "Broadcast output:\n" + bcastSection.trim() + "\n\n"
                    + "If JSON is FEATURE_OFF but SharedPrefs did not update, SystemSettings may not have been running yet when the broadcast fired.");
        }

        return FixResult.success(
                "\"Drive_Mode_LTE_Disable\" set to FEATURE_OFF\n\n"
                        + "Verified on scooter (" + resp.host + "):\n"
                        + "- " + DATA_CFG_PATH + " -> " + readBackJsonVal + "\n"
                        + "- SharedPrefs LTE_FLAG -> " + readBackPrefVal + "\n"
                        + "- Broadcast: " + extractBroadcastLine(bcastSection));
    }

    private static String extractSection(String text, String startMarker, String endMarker) {
        if (text == null) {
            return null;
        }
        int startIdx = text.indexOf(startMarker);
        if (startIdx < 0) {
            return null;
        }
        int bodyStart = startIdx + startMarker.length();
        if (bodyStart < text.length() && text.charAt(bodyStart) == '\r') {
            bodyStart++;
        }
        if (bodyStart < text.length() && text.charAt(bodyStart) == '\n') {
            bodyStart++;
        }
        int endIdx = text.indexOf(endMarker, bodyStart);
        if (endIdx < 0) {
            return text.substring(bodyStart).trim();
        }
        return text.substring(bodyStart, endIdx).trim();
    }

    private static String parseLtePref(String xmlRaw) {
        if (xmlRaw == null || xmlRaw.trim().isEmpty()) {
            return "<empty>";
        }
        String trimmed = xmlRaw.trim();
        if ("MISSING_PREF".equals(trimmed)) {
            return "<missing file>";
        }
        try {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(new StringReader(trimmed));
            int event = parser.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && "string".equals(parser.getName())) {
                    String name = parser.getAttributeValue(null, "name");
                    if (KEY_PREF_LTE.equals(name)) {
                        return parser.nextText();
                    }
                }
                event = parser.next();
            }
            return "NOT_SET";
        } catch (Exception e) {
            return "<xml parse error: " + e.getMessage() + ">";
        }
    }

    private static String extractBroadcastLine(String bcastSection) {
        for (String line : bcastSection.split("\n")) {
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("BCAST_RC=")) {
                return t;
            }
        }
        return "ok";
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }
}
