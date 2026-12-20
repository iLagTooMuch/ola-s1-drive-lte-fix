package com.custom.driveltefix;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * Inspects MoveOS generation config paths (Gen 1/2 and Gen 3), checks broadcast safety guards
 * and existing immutability attributes, applies Drive_Mode_LTE_Disable = "FEATURE_OFF" while
 * preserving file permissions, fires com.olaelectric.configUpdated, and verifies read-back values
 * in both JSON and SharedPreferences.
 */
public final class DriveLteFixManager {

    public enum Status {
        SUCCESS,
        NEEDS_OVERRIDE,
        ERROR
    }

    public enum GenerationProfile {
        GEN1_GEN2(GEN1_DATA_CFG_PATH, GEN1_VENDOR_CFG_PATH),
        GEN3(GEN3_DATA_CFG_PATH, GEN3_VENDOR_CFG_PATH);

        public final String dataPath;
        public final String defaultVendorPath;

        GenerationProfile(String dataPath, String defaultVendorPath) {
            this.dataPath = dataPath;
            this.defaultVendorPath = defaultVendorPath;
        }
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

    interface RpcRunner {
        WifiCanRpcClient.RpcResponse execute(String script, long timeoutSeconds) throws Exception;
    }

    static final String GEN1_DATA_CFG_PATH = "/data/ola/config/som_service_config.json";
    static final String GEN1_VENDOR_CFG_PATH = "/vendor/etc/config/som_service_config.json";
    static final String GEN3_DATA_CFG_PATH = "/data/vendor/ola/config/som_service_config.json";
    static final String GEN3_VENDOR_CFG_PATH = "/vendor/etc/ola/config/som_service_config.json";

    static final String SHARED_PREF_PATH =
            "/data/data/com.olaelectric.connectivityservice/shared_prefs/"
                    + "com.olaelectric.connectivityservice.xml";
    static final String CONNECTIVITY_PKG = "com.olaelectric.connectivityservice";
    static final String BROADCAST_ACTION = "com.olaelectric.configUpdated";
    static final String KEY_DRIVE_LTE = "Drive_Mode_LTE_Disable";
    static final String KEY_PREF_LTE = "com.olaelectric.connectivityservice.LTE_FLAG";

    private static final Pattern STRING_TAG_PATTERN =
            Pattern.compile("<string\\b([^>]*)>([\\s\\S]*?)</string>");
    private static final Pattern NAME_ATTR_PATTERN =
            Pattern.compile("\\bname\\s*=\\s*(['\"])(.*?)\\1");
    private static final Pattern LSATTR_MODE_PATTERN =
            Pattern.compile("^([-aAcCdDeijsStTu]{6,})\\s+(.+)$");
    private static final Pattern LTE_KEY_PATTERN =
            Pattern.compile("\"Drive_Mode_LTE_Disable\"\\s*:\\s*\"[^\"]*\"");

    private final RpcRunner rpcRunner;

    public DriveLteFixManager() {
        this(new WifiCanRpcClient()::executeShellScript);
    }

    DriveLteFixManager(RpcRunner rpcRunner) {
        this.rpcRunner = rpcRunner;
    }

    public FixResult run(boolean overrideGuards) {
        try {
            PrecheckResult precheck = inspectState();
            if (precheck.earlyError != null) {
                return precheck.earlyError;
            }
            if (!overrideGuards && precheck.overrideWarning != null) {
                return precheck.overrideWarning;
            }
            return applyAndVerify(precheck.profile, precheck.serviceVersion, precheck.dataPath);
        } catch (Exception e) {
            return FixResult.error("ERROR: " + e.getMessage());
        }
    }

    static String buildPrecheckScript() {
        return "#!/system/bin/sh\n"
                + "trap 'rm -f /data/local/tmp/dlf.sh' EXIT\n"
                + "echo \"===UID===\"\n"
                + "id -u 2>&1\n"
                + "echo \"===PKG===\"\n"
                + "pm list packages " + CONNECTIVITY_PKG + " 2>&1\n"
                + detectPathsSnippet(null)
                + "echo \"===META===\"\n"
                + "echo \"PROFILE=$PROFILE\"\n"
                + "echo \"SVC_VER=$SVC_VER\"\n"
                + "echo \"DATA_CFG=$DATA_CFG\"\n"
                + "echo \"VENDOR_CFG=$VENDOR_CFG\"\n"
                + "echo \"===LSATTR===\"\n"
                + "if [ -f \"$DATA_CFG\" ]; then\n"
                + "  if command -v toybox >/dev/null 2>&1; then\n"
                + "    toybox lsattr \"$DATA_CFG\" 2>&1\n"
                + "  elif command -v lsattr >/dev/null 2>&1; then\n"
                + "    lsattr \"$DATA_CFG\" 2>&1\n"
                + "  fi\n"
                + "fi\n"
                + "echo \"===SRC===\"\n"
                + "if [ -f \"$DATA_CFG\" ]; then\n"
                + "  echo \"DATA\"\n"
                + "  cat \"$DATA_CFG\" 2>&1\n"
                + "elif [ -f \"$VENDOR_CFG\" ]; then\n"
                + "  echo \"VENDOR\"\n"
                + "  cat \"$VENDOR_CFG\" 2>&1\n"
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
    }

    static String buildApplyScript(GenerationProfile profile) {
        return "#!/system/bin/sh\n"
                + "TMP_CFG=''\n"
                + "trap 'rm -f /data/local/tmp/dlf.sh \"$TMP_CFG\"' EXIT\n"
                + "if [ \"$(id -u 2>/dev/null)\" != '0' ]; then\n"
                + "  echo \"ERR_STEP=not_root\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "if ! pm list packages " + CONNECTIVITY_PKG + " 2>/dev/null | grep -q '" + CONNECTIVITY_PKG + "'; then\n"
                + "  echo \"ERR_STEP=missing_connectivity_package\"\n"
                + "  exit 0\n"
                + "fi\n"
                + detectPathsSnippet(profile)
                + "DATA_DIR=$(dirname \"$DATA_CFG\")\n"
                + "TMP_CFG=\"${DATA_CFG}.dlf-tmp\"\n"
                + "if [ ! -f \"$DATA_CFG\" ]; then\n"
                + "  if [ ! -f \"$VENDOR_CFG\" ]; then\n"
                + "    echo \"ERR_STEP=missing_vendor_json ($VENDOR_CFG)\"\n"
                + "    exit 0\n"
                + "  fi\n"
                + "  mkdir -p \"$DATA_DIR\" 2>&1 || { echo \"ERR_STEP=mkdir_failed\"; exit 0; }\n"
                + "  cp \"$VENDOR_CFG\" \"$DATA_CFG\" 2>&1 || { echo \"ERR_STEP=copy_vendor_failed\"; exit 0; }\n"
                + "fi\n"
                + "ATTR_OUT=''\n"
                + "if command -v toybox >/dev/null 2>&1; then\n"
                + "  ATTR_OUT=$(toybox lsattr \"$DATA_CFG\" 2>/dev/null)\n"
                + "elif command -v lsattr >/dev/null 2>&1; then\n"
                + "  ATTR_OUT=$(lsattr \"$DATA_CFG\" 2>/dev/null)\n"
                + "fi\n"
                + "ATTR_FLAGS=${ATTR_OUT%% *}\n"
                + "case \"$ATTR_FLAGS\" in\n"
                + "  *-*i*) echo \"ERR_STEP=immutable_config\"; exit 0 ;;\n"
                + "esac\n"
                + "ORIG_MODE=''\n"
                + "ORIG_OWNER=''\n"
                + "if command -v toybox >/dev/null 2>&1; then\n"
                + "  ORIG_MODE=$(toybox stat -c '%a' \"$DATA_CFG\" 2>/dev/null || true)\n"
                + "  ORIG_OWNER=$(toybox stat -c '%u:%g' \"$DATA_CFG\" 2>/dev/null || true)\n"
                + "elif command -v stat >/dev/null 2>&1; then\n"
                + "  ORIG_MODE=$(stat -c '%a' \"$DATA_CFG\" 2>/dev/null || true)\n"
                + "  ORIG_OWNER=$(stat -c '%u:%g' \"$DATA_CFG\" 2>/dev/null || true)\n"
                + "fi\n"
                + "case \"$ORIG_MODE\" in\n"
                + "  [0-7][0-7][0-7]|[0-7][0-7][0-7][0-7]) ;;\n"
                + "  *) ORIG_MODE='644' ;;\n"
                + "esac\n"
                + "if [ ! -f \"${DATA_CFG}.bak\" ]; then\n"
                + "  cp -p \"$DATA_CFG\" \"${DATA_CFG}.bak\" 2>&1 || cp \"$DATA_CFG\" \"${DATA_CFG}.bak\" 2>&1 || { echo \"ERR_STEP=backup_failed\"; exit 0; }\n"
                + "fi\n"
                + "KEY_COUNT=$(grep -c '\"Drive_Mode_LTE_Disable\"' \"$DATA_CFG\" 2>/dev/null || echo 0)\n"
                + "if [ \"$KEY_COUNT\" != '1' ]; then\n"
                + "  echo \"ERR_STEP=missing_or_ambiguous_key ($KEY_COUNT)\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "cp \"$DATA_CFG\" \"$TMP_CFG\" 2>&1 || { echo \"ERR_STEP=stage_copy_failed\"; exit 0; }\n"
                + "if command -v toybox >/dev/null 2>&1; then\n"
                + "  toybox sed -i 's/\\(\"Drive_Mode_LTE_Disable\"[[:space:]]*:[[:space:]]*\\)\"[^\"]*\"/\\1\"FEATURE_OFF\"/g' \"$TMP_CFG\" 2>&1 || { echo \"ERR_STEP=sed_replace_failed\"; exit 0; }\n"
                + "else\n"
                + "  sed -i 's/\\(\"Drive_Mode_LTE_Disable\"[[:space:]]*:[[:space:]]*\\)\"[^\"]*\"/\\1\"FEATURE_OFF\"/g' \"$TMP_CFG\" 2>&1 || { echo \"ERR_STEP=sed_replace_failed\"; exit 0; }\n"
                + "fi\n"
                + "chmod \"$ORIG_MODE\" \"$TMP_CFG\" 2>&1 || chmod 644 \"$TMP_CFG\" 2>&1 || { echo \"ERR_STEP=chmod_failed\"; exit 0; }\n"
                + "case \"$ORIG_OWNER\" in\n"
                + "  [0-9]*:[0-9]*) chown \"$ORIG_OWNER\" \"$TMP_CFG\" 2>/dev/null || true ;;\n"
                + "esac\n"
                + "mv \"$TMP_CFG\" \"$DATA_CFG\" 2>&1 || { echo \"ERR_STEP=atomic_swap_failed\"; exit 0; }\n"
                + "TMP_CFG=''\n"
                + "if ! pidof " + CONNECTIVITY_PKG + " >/dev/null 2>&1; then\n"
                + "  am startservice -n " + CONNECTIVITY_PKG + "/.SystemSettings >/dev/null 2>&1\n"
                + "  sleep 1\n"
                + "fi\n"
                + "echo \"===BCAST===\"\n"
                + "am broadcast -a " + BROADCAST_ACTION + " -p " + CONNECTIVITY_PKG + " 2>&1\n"
                + "echo \"BCAST_RC=$?\"\n"
                + "sleep 2\n"
                + "echo \"===VERIFY_PATH===\"\n"
                + "echo \"$DATA_CFG\"\n"
                + "echo \"===VERIFY_JSON===\"\n"
                + "cat \"$DATA_CFG\" 2>&1\n"
                + "echo \"===VERIFY_PREF===\"\n"
                + "if [ -f " + SHARED_PREF_PATH + " ]; then\n"
                + "  cat " + SHARED_PREF_PATH + " 2>&1\n"
                + "else\n"
                + "  echo \"MISSING_PREF\"\n"
                + "fi\n"
                + "echo \"===END===\"\n";
    }

    private static String detectPathsSnippet(GenerationProfile forcedProfile) {
        if (forcedProfile == GenerationProfile.GEN1_GEN2) {
            return "PROFILE=GEN1_GEN2\n"
                    + "DATA_CFG=" + GEN1_DATA_CFG_PATH + "\n"
                    + "VENDOR_CFG=" + GEN1_VENDOR_CFG_PATH + "\n";
        }
        if (forcedProfile == GenerationProfile.GEN3) {
            return "PROFILE=GEN3\n"
                    + "DATA_CFG=" + GEN3_DATA_CFG_PATH + "\n"
                    + "if [ -f " + GEN3_VENDOR_CFG_PATH + " ]; then\n"
                    + "  VENDOR_CFG=" + GEN3_VENDOR_CFG_PATH + "\n"
                    + "elif [ -f " + GEN1_VENDOR_CFG_PATH + " ]; then\n"
                    + "  VENDOR_CFG=" + GEN1_VENDOR_CFG_PATH + "\n"
                    + "else\n"
                    + "  VENDOR_CFG=" + GEN3_VENDOR_CFG_PATH + "\n"
                    + "fi\n";
        }
        return "SVC_VER=$(dumpsys package " + CONNECTIVITY_PKG + " 2>/dev/null | grep -m1 'versionName=' | sed 's/.*versionName=//' | tr -d '\\r')\n"
                + "SVC_MAJOR=${SVC_VER%%.*}\n"
                + "PROFILE=GEN1_GEN2\n"
                + "case \"$SVC_MAJOR\" in\n"
                + "  [0-9]|[0-9][0-9]|[0-9][0-9][0-9])\n"
                + "    if [ \"$SVC_MAJOR\" -ge 7 ] 2>/dev/null; then PROFILE=GEN3; fi\n"
                + "    ;;\n"
                + "esac\n"
                + "if [ -f " + GEN3_DATA_CFG_PATH + " ] || [ -f " + GEN3_VENDOR_CFG_PATH + " ] || [ -d /data/vendor/ola/config ]; then\n"
                + "  PROFILE=GEN3\n"
                + "fi\n"
                + "if [ \"$PROFILE\" = 'GEN3' ]; then\n"
                + "  DATA_CFG=" + GEN3_DATA_CFG_PATH + "\n"
                + "  if [ -f " + GEN3_VENDOR_CFG_PATH + " ]; then\n"
                + "    VENDOR_CFG=" + GEN3_VENDOR_CFG_PATH + "\n"
                + "  elif [ -f " + GEN1_VENDOR_CFG_PATH + " ]; then\n"
                + "    VENDOR_CFG=" + GEN1_VENDOR_CFG_PATH + "\n"
                + "  else\n"
                + "    VENDOR_CFG=" + GEN3_VENDOR_CFG_PATH + "\n"
                + "  fi\n"
                + "else\n"
                + "  DATA_CFG=" + GEN1_DATA_CFG_PATH + "\n"
                + "  VENDOR_CFG=" + GEN1_VENDOR_CFG_PATH + "\n"
                + "fi\n";
    }

    private static final class PrecheckResult {
        final GenerationProfile profile;
        final String serviceVersion;
        final String dataPath;
        final FixResult overrideWarning;
        final FixResult earlyError;

        private PrecheckResult(
                GenerationProfile profile,
                String serviceVersion,
                String dataPath,
                FixResult overrideWarning,
                FixResult earlyError) {
            this.profile = profile;
            this.serviceVersion = serviceVersion;
            this.dataPath = dataPath;
            this.overrideWarning = overrideWarning;
            this.earlyError = earlyError;
        }

        static PrecheckResult ok(GenerationProfile profile, String svcVer, String dataPath, FixResult warning) {
            return new PrecheckResult(profile, svcVer, dataPath, warning, null);
        }

        static PrecheckResult fail(FixResult error) {
            return new PrecheckResult(GenerationProfile.GEN1_GEN2, "", GEN1_DATA_CFG_PATH, null, error);
        }
    }

    private PrecheckResult inspectState() throws Exception {
        WifiCanRpcClient.RpcResponse resp = rpcRunner.execute(buildPrecheckScript(), 12);
        if (resp.status == WifiCanRpcClient.RESP_FAIL) {
            return PrecheckResult.fail(
                    FixResult.error("ERROR: Pre-check returned RESP_FAIL (" + resp.host + "):\n"
                            + resp.statusMsg));
        }

        String out = resp.statusMsg;
        String uidText = nonNull(extractSection(out, "===UID===", "===PKG===")).trim();
        if (!"0".equals(uidText)) {
            return PrecheckResult.fail(FixResult.error(
                    "ERROR: diagnostics_server did not give root shell access.\n"
                            + "Host: " + resp.host + "\n"
                            + "id -u output: " + (uidText.isEmpty() ? out : uidText)));
        }

        String pkgSection = nonNull(extractSection(out, "===PKG===", "===META==="));
        if (!pkgSection.contains(CONNECTIVITY_PKG)) {
            return PrecheckResult.fail(FixResult.error(
                    "ERROR: " + CONNECTIVITY_PKG + " is not installed on this scooter variant."));
        }

        String metaSection = nonNull(extractSection(out, "===META===", "===LSATTR==="));
        String profileRaw = metaValue(metaSection, "PROFILE");
        GenerationProfile profile = "GEN3".equals(profileRaw)
                ? GenerationProfile.GEN3
                : GenerationProfile.GEN1_GEN2;
        String serviceVersion = metaValue(metaSection, "SVC_VER");
        String dataCfgPath = metaValue(metaSection, "DATA_CFG");
        if (dataCfgPath.isEmpty()) {
            dataCfgPath = profile.dataPath;
        }
        String vendorCfgPath = metaValue(metaSection, "VENDOR_CFG");
        if (vendorCfgPath.isEmpty()) {
            vendorCfgPath = profile.defaultVendorPath;
        }

        String lsattrSection = nonNull(extractSection(out, "===LSATTR===", "===SRC==="));
        if (isImmutableAttrOutput(lsattrSection, dataCfgPath)) {
            return PrecheckResult.fail(FixResult.error(
                    "ERROR: " + dataCfgPath + " is marked immutable (+i), e.g. by OpenDash's OTA block.\n"
                            + "Disable that lock in OpenDash (or clear chattr -i) before modifying it here."));
        }

        String srcSection = extractSection(out, "===SRC===", "===PREF===");
        if (srcSection == null || srcSection.trim().isEmpty()) {
            return PrecheckResult.fail(FixResult.error(
                    "ERROR: Unexpected empty response when reading config JSON.\n"
                            + "Raw output:\n" + out));
        }

        int nl = srcSection.indexOf('\n');
        String srcTag = nl >= 0 ? srcSection.substring(0, nl).trim() : srcSection.trim();
        String jsonRaw = nl >= 0 ? srcSection.substring(nl + 1).trim() : "";

        if ("MISSING".equals(srcTag)) {
            return PrecheckResult.fail(FixResult.error(
                    "ERROR: Neither " + dataCfgPath + " nor "
                            + vendorCfgPath + " exists on the scooter."));
        }

        String configSourcePath = "DATA".equals(srcTag) ? dataCfgPath : vendorCfgPath;
        JSONObject rootJson;
        try {
            rootJson = new JSONObject(jsonRaw);
        } catch (Exception je) {
            return PrecheckResult.fail(FixResult.error(
                    "ERROR: Failed to parse config JSON from " + configSourcePath + ": "
                            + je.getMessage() + "\nSnippet: " + truncate(jsonRaw, 300)));
        }

        JSONObject conn = rootJson.optJSONObject("connectivity_service");
        if (conn == null) {
            return PrecheckResult.fail(FixResult.error(
                    "ERROR: Missing \"connectivity_service\" section in " + configSourcePath + "."));
        }

        if (!conn.has(KEY_DRIVE_LTE) || !(conn.opt(KEY_DRIVE_LTE) instanceof String)
                || countLteKeys(jsonRaw) != 1) {
            return PrecheckResult.fail(FixResult.error(
                    "ERROR: " + KEY_DRIVE_LTE + " is absent or duplicated in " + configSourcePath
                            + "; leaving configuration unmodified."));
        }

        String band3Action = conn.has("Band3_Action") ? String.valueOf(conn.opt("Band3_Action")) : "<missing>";
        String jioGain = conn.has("JioBands_dBGain") ? String.valueOf(conn.opt("JioBands_dBGain")) : "<missing>";
        Object cfunCloudObj = conn.has("Activate_CFUN0_From_Cloud") ? conn.opt("Activate_CFUN0_From_Cloud") : null;
        String currentDriveDisable = conn.getString(KEY_DRIVE_LTE);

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
            sb.append("- Variant profile: ").append(profileLabel(profile, serviceVersion)).append("\n");
            sb.append("- Config source: ").append(configSourcePath).append("\n");
            sb.append("- Target file: ").append(dataCfgPath).append("\n");
            sb.append("- ").append(KEY_DRIVE_LTE).append(" (JSON): ").append(currentDriveDisable).append("\n");
            sb.append("- SharedPrefs LTE_FLAG: ").append(currentPref).append("\n\n");
            sb.append("Stopped before applying changes. Tap \"Override & Apply Anyway\" only if you accept those side effects.");
            return PrecheckResult.ok(profile, serviceVersion, dataCfgPath, FixResult.needsOverride(sb.toString()));
        }

        return PrecheckResult.ok(profile, serviceVersion, dataCfgPath, null);
    }

    private FixResult applyAndVerify(
            GenerationProfile profile, String serviceVersion, String expectedDataPath) throws Exception {
        WifiCanRpcClient.RpcResponse resp = rpcRunner.execute(buildApplyScript(profile), 20);
        if (resp.status == WifiCanRpcClient.RESP_FAIL) {
            return FixResult.error("ERROR: Apply command returned RESP_FAIL (" + resp.host + "):\n"
                    + resp.statusMsg);
        }

        String out = resp.statusMsg;
        if (out.contains("ERR_STEP=immutable_config")) {
            return FixResult.error("ERROR: " + expectedDataPath
                    + " is marked immutable (+i), e.g. by OpenDash's OTA block.");
        }
        if (out.contains("ERR_STEP=")) {
            return FixResult.error("ERROR: Shell update step failed:\n" + out);
        }

        String bcastSection = extractSection(out, "===BCAST===", "===VERIFY_PATH===");
        String verifyPath = nonNull(extractSection(out, "===VERIFY_PATH===", "===VERIFY_JSON===")).trim();
        if (verifyPath.isEmpty()) {
            verifyPath = expectedDataPath;
        }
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
                    + "- " + verifyPath + " -> \"" + readBackJsonVal + "\"\n"
                    + "- SharedPrefs (" + KEY_PREF_LTE + ") -> \"" + readBackPrefVal + "\"\n\n"
                    + "Broadcast output:\n" + bcastSection.trim() + "\n\n"
                    + "If JSON is FEATURE_OFF but SharedPrefs did not update, SystemSettings may not have been running yet when the broadcast fired.");
        }

        return FixResult.success(
                "\"Drive_Mode_LTE_Disable\" set to FEATURE_OFF\n\n"
                        + "Verified on scooter (" + resp.host + " · "
                        + profileLabel(profile, serviceVersion) + "):\n"
                        + "- " + verifyPath + " -> " + readBackJsonVal + "\n"
                        + "- SharedPrefs LTE_FLAG -> " + readBackPrefVal + "\n"
                        + "- Broadcast: " + extractBroadcastLine(bcastSection));
    }

    static String parseLtePref(String xmlRaw) {
        if (xmlRaw == null || xmlRaw.trim().isEmpty()) {
            return "<empty>";
        }
        String trimmed = xmlRaw.trim();
        if ("MISSING_PREF".equals(trimmed)) {
            return "<missing file>";
        }
        if (!trimmed.contains("<map")) {
            return "<unexpected pref output>";
        }
        Matcher tagMatcher = STRING_TAG_PATTERN.matcher(trimmed);
        while (tagMatcher.find()) {
            String attrs = tagMatcher.group(1);
            Matcher nameMatcher = NAME_ATTR_PATTERN.matcher(attrs);
            if (nameMatcher.find() && KEY_PREF_LTE.equals(nameMatcher.group(2))) {
                return unescapeXml(tagMatcher.group(2).trim());
            }
        }
        return "NOT_SET";
    }

    static int countLteKeys(String jsonRaw) {
        Matcher m = LTE_KEY_PATTERN.matcher(jsonRaw);
        int count = 0;
        while (m.find()) {
            count++;
        }
        return count;
    }

    static boolean isImmutableAttrOutput(String lsattrSection, String expectedPath) {
        if (lsattrSection == null) {
            return false;
        }
        for (String line : lsattrSection.split("\\r?\\n")) {
            Matcher m = LSATTR_MODE_PATTERN.matcher(line.trim());
            if (m.matches() && m.group(2).contains(expectedPath) && m.group(1).indexOf('i') >= 0) {
                return true;
            }
        }
        return false;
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

    private static String metaValue(String metaSection, String key) {
        String prefix = key + "=";
        for (String line : metaSection.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(prefix)) {
                return trimmed.substring(prefix.length()).trim();
            }
        }
        return "";
    }

    private static String profileLabel(GenerationProfile profile, String serviceVersion) {
        String base = profile == GenerationProfile.GEN3 ? "Gen 3" : "Gen 1/2";
        return serviceVersion == null || serviceVersion.isEmpty()
                ? base
                : base + " · svc " + serviceVersion;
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

    private static String unescapeXml(String s) {
        return s.replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }
}
