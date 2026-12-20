# ⚠️ The fix has been incorporated in [OpenDash](https://github.com/abhijithvijayan/opendash), it is recommended to use its implementation because it re-applies the fix automatically if it is overwritten by the scooter and also adds correct mapping for Gen 3 Scooters.

# ola-s1-drive-lte-fix

Minimal on-scooter Android app (**Drive LTE Fix**) for MoveOS (Ola S1 Gen 1/2 Android 10 headunits) that sets `"Drive_Mode_LTE_Disable"` to `"FEATURE_OFF"` in `som_service_config.json`, notifies `com.olaelectric.connectivityservice`, and verifies that both the JSON config and SharedPreferences read back `"FEATURE_OFF"`.

---

## Why this exists

On affected MoveOS builds, `com.olaelectric.connectivityservice` (`SystemSettings` / `VehicleParserManager`) can disable the cellular modem (`AT+CFUN=0` on `/dev/smd8`) whenever the scooter enters **Drive** mode if `Drive_Mode_LTE_Disable` is enabled (`"TRUE"`).

Even if `Drive_Mode_LTE_Disable` is changed to `"FALSE"`, MoveOS's `VehicleParserManager` handles `CommandFromVehicle.DCDC_LOW_THRESH_REACHED` by automatically flipping `"FALSE"` back to `"TRUE"`, re-enabling Drive-mode cellular shutdown. When set to `"FEATURE_OFF"`, `VehicleParserManager` retains `"FEATURE_OFF"` instead of flipping it back, and `OTAConfigDataBroadcast` re-enables cellular (`setSimModule(true)`) when applying the updated config.

---

## When to use this (symptoms)

This app targets a **software configuration issue** where cellular connectivity works while parked but cuts out while riding:

- Mobile data / LTE works right after boot or while parked/charging, then **drops as soon as you switch into Drive mode**.
- Cellular may come back after parking or rebooting, only to disconnect again on the next ride.
- Onboard navigation struggles with re-rerouting or appears offline when riding but works perfectly when scooter is in park.
- Inspecting `/data/ola/config/som_service_config.json` and `/data/data/com.olaelectric.connectivityservice/shared_prefs/com.olaelectric.connectivityservice.xml` shows `Drive_Mode_LTE_Disable` / `LTE_FLAG` set to `"TRUE"` (or oscillating between `"FALSE"` and `"TRUE"`).

---

## When it will NOT work

This app only changes a MoveOS software setting. It **will not fix**:

1. **Hardware or dead-eSIM failures (like an unresponsive UICC/modem)**
   - If cellular **never works even in Park / idle** (not only in Drive mode), the issue is unlikely to be `Drive_Mode_LTE_Disable`.
   - Typical indicators observed on a failed headunit/eSIM include:
     - `gsm.sim.state` reporting `CARD_IO_ERROR,ABSENT`
     - `AT+QCCID` returning `ERROR`
     - `AT+CPIN?` returning `+CME ERROR: SIM failure`
     - `QCRIL_UIM_CARD` logging `QMI_UIM_CARD_STATE_ABSENT` (`card_error: 3`)
   - Setting `Drive_Mode_LTE_Disable` to `"FEATURE_OFF"` cannot revive a physically dead eSIM chip or broken SIM communication path; that requires hardware service / headunit replacement.

2. **Patched, locked-down, or non-matching `diagnostics_server` builds**
   - The app communicates on-device over unauthenticated plaintext gRPC (`127.0.0.1:50005`, with `::1:50005` fallback) to `/vendor/bin/diagnostics_server` (`/wifican.WifiCanRpc/ExecuteADBCommand` running as `uid=0`).
   - It will fail and report `ERROR:` on firmware where:
     - `diagnostics_server` is disabled or unreachable on loopback port `50005`
     - `ExecuteADBCommand` has been removed / disabled (returns gRPC `UNIMPLEMENTED`)
     - TLS authentication (`tls_config.auth_enabled: true`) is enabled on port `50005`
     - `com.olaelectric.connectivityservice` or `/data/ola/config/som_service_config.json` differs significantly (for instance, non HMI variants (S1X, S1X+, S1Z, Roadster etc. or Gen 3 S1 Pro/Pro+) with different service layouts)

---

## How it works

1. **Connects locally via gRPC (`WifiCanRpcClient`):**
   - Calls `/wifican.WifiCanRpc/ExecuteADBCommand` on `127.0.0.1:50005` (falling back to `::1:50005`).
   - Encodes multi-line `/system/bin/sh` scripts in Base64 and passes a space-free `sh -c echo${IFS}<b64>|base64${IFS}-d>/data/local/tmp/dlf.sh&&sh${IFS}/data/local/tmp/dlf.sh` invocation (`diagnostics_server` splits command arguments on spaces). Cleans up `/data/local/tmp/dlf.sh` on exit.

2. **Runs pre-flight & broadcast safety checks (`DriveLteFixManager`):**
   - Confirms root shell execution (`uid=0`).
   - Reads `/data/ola/config/som_service_config.json` (or `/vendor/etc/config/som_service_config.json` if the `/data` copy does not exist yet) and `com.olaelectric.connectivityservice.xml`.
   - Checks three sibling keys in `connectivity_service` before firing `com.olaelectric.configUpdated`, because `OTAConfigDataBroadcast` evaluates all of them whenever that broadcast is received:
     - `Band3_Action == "no_action"` (otherwise `OTAConfigDataBroadcast` calls `setBand3Toggle()`, which runs `reboot` after 2 seconds)
     - `JioBands_dBGain == "no_action"` (otherwise it writes RF NV band gains)
     - `Activate_CFUN0_From_Cloud == false` (otherwise it can disable the SIM via `AT+CFUN=0` for `CFUN_Exit_Timer` seconds)
   - If any safety guard differs from default, it stops before modifying anything, displays the current config and side-effect warnings, and offers **Override & Apply Anyway** and **Retry** buttons.

3. **Applies change, broadcasts reload, and verifies read-back:**
   - Copies `/vendor/etc/config/som_service_config.json` to `/data/ola/config/som_service_config.json` if absent.
   - Creates `/data/ola/config/som_service_config.json.bak` if no backup exists yet.
   - Sets `"Drive_Mode_LTE_Disable": "FEATURE_OFF"` and `chmod 644`.
   - Starts `com.olaelectric.connectivityservice/.SystemSettings` if the process is not running, then sends `am broadcast -a com.olaelectric.configUpdated -p com.olaelectric.connectivityservice`.
   - Waits 2 seconds, re-reads both `/data/ola/config/som_service_config.json` and `/data/data/com.olaelectric.connectivityservice/shared_prefs/com.olaelectric.connectivityservice.xml`, and parses both to verify they both equal `"FEATURE_OFF"`.
   - Displays `"Drive_Mode_LTE_Disable" set to FEATURE_OFF` on verified success, or `ERROR: <reason>` with diagnostic details on failure.

---

## Building from source

### Prerequisites
- JDK 17
- Android SDK Platform 34 (`platforms;android-34`) and Build-Tools 34.0.0 (`build-tools;34.0.0`)

### Build
```sh
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew assembleDebug
```
On Windows PowerShell:
```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`.

---

## Usage on scooter
1. Sideload `app-debug.apk` onto the headunit (for example via ADB: `adb install app-debug.apk`).
2. Launch **Drive LTE Fix** on the headunit screen.
3. Read the status box:
   - Green `"Drive_Mode_LTE_Disable" set to FEATURE_OFF`: both JSON and SharedPreferences updated and verified.
   - Yellow warning: one of the sibling broadcast guards differed from defaults; inspect the values before tapping **Override & Apply Anyway**.
   - Red `ERROR: ...`: inspect the printed reason (gRPC unavailable, missing `uid=0`, missing config file, or read-back mismatch).

---

## Disclaimer

Use at your own risk. This tool executes shell commands over `diagnostics_server` (`uid=0`) and modifies system configuration under `/data/ola/config/`. Backups are written to `/data/ola/config/som_service_config.json.bak` before modification if one does not already exist, and source code is kept minimal so you can audit every command it executes before building or installing.
