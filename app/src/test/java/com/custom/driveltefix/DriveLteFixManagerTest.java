package com.custom.driveltefix;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class DriveLteFixManagerTest {

    private static final String BASE_JSON = "{\n"
            + "  \"connectivity_service\": {\n"
            + "    \"beaconing_app_event\": false,\n"
            + "    \"CFUN_Exit_Timer\": 600,\n"
            + "    \"Activate_CFUN0_From_Cloud\": false,\n"
            + "    \"JioBands_dBGain\": \"no_action\",\n"
            + "    \"Band3_Action\": \"no_action\",\n"
            + "    \"Drive_Mode_LTE_Disable\": \"TRUE\"\n"
            + "  }\n"
            + "}";

    private static String prefXml(String value) {
        return "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
                + "<map>\n"
                + "    <string name=\"com.olaelectric.connectivityservice.LTE_FLAG\">"
                + value + "</string>\n"
                + "</map>";
    }

    private static String inspectResponse(
            String profile, String svcVer, String dataCfg, String vendorCfg,
            String lsattr, String srcTag, String json, String pref) {
        return "===UID===\n0\n"
                + "===PKG===\npackage:com.olaelectric.connectivityservice\n"
                + "===META===\n"
                + "PROFILE=" + profile + "\n"
                + "SVC_VER=" + svcVer + "\n"
                + "DATA_CFG=" + dataCfg + "\n"
                + "VENDOR_CFG=" + vendorCfg + "\n"
                + "===LSATTR===\n" + lsattr + "\n"
                + "===SRC===\n" + srcTag + "\n" + json + "\n"
                + "===PREF===\n" + pref + "\n"
                + "===END===\n";
    }

    @Test
    public void appliesGen3PathWhenDetectedAndVerifiesReadBack() {
        List<String> executedScripts = new ArrayList<>();
        DriveLteFixManager manager = new DriveLteFixManager((script, timeout) -> {
            executedScripts.add(script);
            if (executedScripts.size() == 1) {
                return new WifiCanRpcClient.RpcResponse("127.0.0.1", WifiCanRpcClient.RESP_SUCCESS,
                        inspectResponse(
                                "GEN3",
                                "7.1.4",
                                DriveLteFixManager.GEN3_DATA_CFG_PATH,
                                DriveLteFixManager.GEN3_VENDOR_CFG_PATH,
                                "",
                                "VENDOR",
                                BASE_JSON,
                                prefXml("TRUE")));
            }
            assertTrue(script.contains(DriveLteFixManager.GEN3_DATA_CFG_PATH));
            assertTrue(script.contains("stat -c '%a'"));
            assertTrue(script.contains("chmod \"$ORIG_MODE\""));
            assertFalse(script.contains("chattr +i"));
            return new WifiCanRpcClient.RpcResponse("127.0.0.1", WifiCanRpcClient.RESP_SUCCESS,
                    "===BCAST===\nBroadcast completed: result=0\nBCAST_RC=0\n"
                            + "===VERIFY_PATH===\n" + DriveLteFixManager.GEN3_DATA_CFG_PATH + "\n"
                            + "===VERIFY_JSON===\n" + BASE_JSON.replace("\"TRUE\"", "\"FEATURE_OFF\"") + "\n"
                            + "===VERIFY_PREF===\n" + prefXml("FEATURE_OFF") + "\n===END===\n");
        });

        DriveLteFixManager.FixResult result = manager.run(false);
        assertEquals(DriveLteFixManager.Status.SUCCESS, result.status);
        assertTrue(result.message.startsWith("\"Drive_Mode_LTE_Disable\" set to FEATURE_OFF"));
        assertTrue(result.message.contains("Gen 3"));
        assertTrue(result.message.contains(DriveLteFixManager.GEN3_DATA_CFG_PATH));
    }

    @Test
    public void stopsWithOverrideWarningBeforeModifyingAndAllowsOverride() {
        String riskyJson = BASE_JSON.replace(
                "\"Band3_Action\": \"no_action\"", "\"Band3_Action\": \"enable\"");
        List<String> executedScripts = new ArrayList<>();
        DriveLteFixManager manager = new DriveLteFixManager((script, timeout) -> {
            executedScripts.add(script);
            if (executedScripts.size() == 1 || (executedScripts.size() == 2 && script.contains("===META==="))) {
                return new WifiCanRpcClient.RpcResponse("127.0.0.1", WifiCanRpcClient.RESP_SUCCESS,
                        inspectResponse(
                                "GEN1_GEN2",
                                "5.0.1",
                                DriveLteFixManager.GEN1_DATA_CFG_PATH,
                                DriveLteFixManager.GEN1_VENDOR_CFG_PATH,
                                "--------------e-- /data/ola/config/som_service_config.json",
                                "DATA",
                                riskyJson,
                                prefXml("TRUE")));
            }
            assertTrue(script.contains(DriveLteFixManager.GEN1_DATA_CFG_PATH));
            return new WifiCanRpcClient.RpcResponse("127.0.0.1", WifiCanRpcClient.RESP_SUCCESS,
                    "===BCAST===\nBroadcast completed: result=0\nBCAST_RC=0\n"
                            + "===VERIFY_PATH===\n" + DriveLteFixManager.GEN1_DATA_CFG_PATH + "\n"
                            + "===VERIFY_JSON===\n" + riskyJson.replace("\"TRUE\"", "\"FEATURE_OFF\"") + "\n"
                            + "===VERIFY_PREF===\n" + prefXml("FEATURE_OFF") + "\n===END===\n");
        });

        DriveLteFixManager.FixResult blocked = manager.run(false);
        assertEquals(DriveLteFixManager.Status.NEEDS_OVERRIDE, blocked.status);
        assertTrue(blocked.message.contains("Band3_Action"));
        assertTrue(blocked.message.contains("Gen 1/2"));
        assertEquals(1, executedScripts.size());

        DriveLteFixManager.FixResult overridden = manager.run(true);
        assertEquals(DriveLteFixManager.Status.SUCCESS, overridden.status);
        assertTrue(overridden.message.contains(DriveLteFixManager.GEN1_DATA_CFG_PATH));
    }

    @Test
    public void abortsSafelyWhenImmutableLockPresent() {
        DriveLteFixManager manager = new DriveLteFixManager((script, timeout) ->
                new WifiCanRpcClient.RpcResponse("127.0.0.1", WifiCanRpcClient.RESP_SUCCESS,
                        inspectResponse(
                                "GEN3",
                                "7.1.4",
                                DriveLteFixManager.GEN3_DATA_CFG_PATH,
                                DriveLteFixManager.GEN3_VENDOR_CFG_PATH,
                                "----i--------e-- /data/vendor/ola/config/som_service_config.json",
                                "DATA",
                                BASE_JSON,
                                prefXml("TRUE"))));

        DriveLteFixManager.FixResult result = manager.run(false);
        assertEquals(DriveLteFixManager.Status.ERROR, result.status);
        assertTrue(result.message.contains("immutable (+i)"));
    }

    @Test
    public void reportsReadBackMismatchAsError() {
        List<Integer> calls = new ArrayList<>();
        DriveLteFixManager manager = new DriveLteFixManager((script, timeout) -> {
            calls.add(1);
            if (calls.size() == 1) {
                return new WifiCanRpcClient.RpcResponse("127.0.0.1", WifiCanRpcClient.RESP_SUCCESS,
                        inspectResponse(
                                "GEN1_GEN2",
                                "5.0.1",
                                DriveLteFixManager.GEN1_DATA_CFG_PATH,
                                DriveLteFixManager.GEN1_VENDOR_CFG_PATH,
                                "",
                                "DATA",
                                BASE_JSON,
                                prefXml("TRUE")));
            }
            return new WifiCanRpcClient.RpcResponse("127.0.0.1", WifiCanRpcClient.RESP_SUCCESS,
                    "===BCAST===\nBroadcast completed: result=0\nBCAST_RC=0\n"
                            + "===VERIFY_PATH===\n" + DriveLteFixManager.GEN1_DATA_CFG_PATH + "\n"
                            + "===VERIFY_JSON===\n" + BASE_JSON.replace("\"TRUE\"", "\"FEATURE_OFF\"") + "\n"
                            + "===VERIFY_PREF===\n" + prefXml("TRUE") + "\n===END===\n");
        });

        DriveLteFixManager.FixResult result = manager.run(false);
        assertEquals(DriveLteFixManager.Status.ERROR, result.status);
        assertTrue(result.message.contains("did not both read back FEATURE_OFF"));
    }
}
