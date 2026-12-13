import importlib.util
import json
import subprocess
import sys
import unittest
from pathlib import Path

HOOK = Path(__file__).resolve().parents[2] / ".claude" / "hooks" / "adb_guard.py"
SPEC = importlib.util.spec_from_file_location("adb_guard", HOOK)
adb_guard = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(adb_guard)


class AdbGuardTest(unittest.TestCase):
    def assertAllowed(self, command):
        self.assertIsNone(adb_guard.decide(command), command)

    def assertDenied(self, command, fragment):
        reason = adb_guard.decide(command)
        self.assertIsNotNone(reason, command)
        self.assertIn(fragment, reason)

    def test_discovery_and_non_adb_commands_pass(self):
        for command in [
            "adb devices -l",
            "adb kill-server",
            "android/gradlew -p android :app:assembleDebug",
            "echo adb shell",
            "grep -rn 'adb shell' scripts/",
        ]:
            self.assertAllowed(command)

    def test_emulator_serials_pass(self):
        for command in [
            "adb -s emulator-5554 shell am start -n x/y",
            'adb -s "$EMULATOR_SERIAL" install -r android/app/build/outputs/apk/debug/app-debug.apk',
            "timeout 30 adb -s emulator-5554 emu kill",
            "adb -s emulator-5554 shell pm clear com.vinicius741.webnovelarchiver.nativeapp.instrumentation",
            "EMULATOR_SERIAL=emulator-5554; adb -s $EMULATOR_SERIAL logcat -d | tail",
        ]:
            self.assertAllowed(command)

    def test_unqualified_device_commands_are_denied(self):
        self.assertDenied("adb shell am start -n x/y", "explicit emulator serial")
        self.assertDenied("adb devices && adb install app-debug.apk", "explicit emulator serial")
        self.assertDenied("/opt/android-sdk/platform-tools/adb logcat -d", "explicit emulator serial")

    def test_physical_devices_are_denied(self):
        self.assertDenied("adb -s R5CT12345 install app-debug.apk", "physical device")

    def test_release_and_beta_installs_are_denied(self):
        self.assertDenied("adb -s emulator-5554 install -r android/app/build/outputs/apk/release/app-release.apk", "debug APK")
        self.assertDenied("adb -s emulator-5554 install apk-output/app-beta.apk", "debug APK")

    def test_wiping_the_debug_library_is_denied(self):
        self.assertDenied("adb -s emulator-5554 uninstall com.vinicius741.webnovelarchiver.nativeapp.debug", "test library")
        self.assertDenied("adb -s emulator-5554 shell pm clear com.vinicius741.webnovelarchiver.nativeapp.debug", "test library")

    def test_hook_protocol(self):
        event = {"tool_name": "Bash", "tool_input": {"command": "adb shell ls"}}
        out = subprocess.run([sys.executable, str(HOOK)], input=json.dumps(event), capture_output=True, text=True, timeout=10)
        decision = json.loads(out.stdout)["hookSpecificOutput"]
        self.assertEqual("deny", decision["permissionDecision"])
        allowed = subprocess.run(
            [sys.executable, str(HOOK)],
            input=json.dumps({"tool_name": "Bash", "tool_input": {"command": "ls"}}),
            capture_output=True,
            text=True,
            timeout=10,
        )
        self.assertEqual("", allowed.stdout)


if __name__ == "__main__":
    unittest.main()
