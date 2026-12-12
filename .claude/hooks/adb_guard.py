#!/usr/bin/env python3
"""PreToolUse guard for Bash: keeps adb on the emulator and away from the owner's debug library.

Denies, with a reason the agent can act on:
- device-targeting adb commands without `-s emulator-<port>` (a literal non-emulator serial is a phone);
- installing a release or beta APK (the emulator runs the debug variant; the others start empty);
- uninstalling or `pm clear`-ing the debug app, which wipes the owner's test library.
"""

import json
import re
import shlex
import sys

DEBUG_APP = "com.vinicius741.webnovelarchiver.nativeapp.debug"
NO_DEVICE_SUBCOMMANDS = {"devices", "start-server", "kill-server", "version", "help", "connect", "disconnect", "pair", "mdns", "keygen"}
FLAGS_WITH_VALUE = {"-s", "-t", "-H", "-P", "-L"}


def segments(command: str):
    """Shell words per simple command (split on ;, &&, ||, |, newlines); best effort."""
    for part in re.split(r"\|\||&&|[;|\n]", command):
        try:
            words = shlex.split(part, comments=True)
        except ValueError:
            words = part.split()
        while words and re.match(r"^[A-Za-z_][A-Za-z0-9_]*=", words[0]):
            words = words[1:]
        while words and words[0] in {"sudo", "timeout", "nice", "env", "command", "exec"}:
            words = words[1:]
            while words and (words[0].startswith("-") or re.match(r"^\d+[smhd]?$", words[0])):
                words = words[1:]
        if words:
            yield words


def check_adb(words):
    serial = None
    i = 1
    while i < len(words) and words[i].startswith("-"):
        if words[i] in FLAGS_WITH_VALUE and i + 1 < len(words):
            if words[i] == "-s":
                serial = words[i + 1]
            i += 2
        else:
            i += 1
    rest = words[i:]
    sub = rest[0] if rest else ""
    if sub in NO_DEVICE_SUBCOMMANDS or not sub:
        return None
    if serial is None:
        return (
            "adb needs an explicit emulator serial: resolve one with `adb devices -l` and run "
            "`adb -s emulator-5554 ...` (or -s \"$EMULATOR_SERIAL\"). No phone is attached; the phone updates from GitHub releases."
        )
    if not serial.startswith("$") and not serial.startswith("emulator-"):
        return f"adb -s {serial} targets a physical device. Only emulator-* serials may be driven by agents."
    text = " ".join(rest)
    if sub in {"install", "install-multiple"} and re.search(r"(app-(release|beta)[^ ]*\.apk|/(release|beta)/)", text):
        return "Install the debug APK (android/app/build/outputs/apk/debug/app-debug.apk) on the emulator; release and beta are separate, empty apps."
    if sub == "uninstall" and DEBUG_APP in rest:
        return f"Uninstalling {DEBUG_APP} deletes the owner's test library. Reinstall over it instead."
    if sub == "shell" and DEBUG_APP in text and re.search(r"\bpm\s+(clear|uninstall)\b", text):
        return f"pm clear/uninstall of {DEBUG_APP} deletes the owner's test library."
    return None


def decide(command: str):
    for words in segments(command):
        if words[0] == "adb" or words[0].endswith("/adb"):
            reason = check_adb(words)
            if reason:
                return reason
    return None


def main() -> int:
    try:
        event = json.load(sys.stdin)
    except json.JSONDecodeError:
        return 0
    if event.get("tool_name") != "Bash":
        return 0
    reason = decide(event.get("tool_input", {}).get("command", ""))
    if reason:
        json.dump(
            {"hookSpecificOutput": {"hookEventName": "PreToolUse", "permissionDecision": "deny", "permissionDecisionReason": reason}},
            sys.stdout,
        )
    return 0


if __name__ == "__main__":
    sys.exit(main())
