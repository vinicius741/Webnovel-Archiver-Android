---
name: emulator-recovery
description: >
  Diagnose and fix the webnovel_api36 Android emulator when it will not start or dies during
  boot: a device panel or `emulator` command reporting "failed to boot", "could not start",
  "killed by SIGSEGV", adb "error: closed" while waiting for the device, a qemu core dump, or
  no emulator-* serial in `adb devices`. USE THIS whenever the emulator is needed (QA,
  screenshots, installs, redeploy) and it is not running or crashes. The known fix on this Linux host is booting with the host GPU through
  scripts/emulator/start_emulator.sh. Do NOT use for app crashes inside a healthy emulator
  (use logcat).
---

# Emulator recovery (webnovel_api36)

Goal: `emulator-5554` booted with the user's debug library intact. Never fix it by wiping data.

## Start

- Run `scripts/emulator/start_emulator.sh` first, always. Its log path is in its output.
- The T3 device panel cannot boot this AVD: it uses `-gpu auto`, which segfaults here, and takes no
  emulator flags. After the script boots it, `device_list` and open the `emulator-5554` id, not the
  stopped `webnovel_api36` AVD entry.

## Software renderer segfault

- Symptoms: adb `getprop` gives `error: closed`, "killed by SIGSEGV before coming online", or a
  manual launch exits 139 right after `emulatorSetupEnvironment: Environment scene is not required`.
- Snapshot, display variables, KVM and AVD data are not the cause; cold boot crashes the same way.
- Confirm before trying anything else:

```bash
coredumpctl list --no-pager | grep qemu-system | tail -3
coredumpctl debug <PID> --debugger-arguments="-batch -ex 'x/2gx \$rsp' -ex 'info proc mappings'" --no-pager \
  | grep -E "libGLESv2|SwiftShader|lvp_icd"
```

- A return address in `emulator/lib64/gles_swiftshader/libGLESv2.so` or lavapipe mappings means
  this crash. The fix is `-gpu host`, which the script uses.

## SDK image not mounted

- Symptoms: Gradle says `JAVA_HOME is set to an invalid directory`, the script says the emulator
  binary is missing, or `ls ~/Android` is empty.
- SDK, JDK and AVD all live on the loop-mounted image `/var/home/bazzite/Android-avd-ext4/avd.ext4`
  at `/var/mnt/android-avd`. Confirm with `findmnt /var/mnt/android-avd` (empty) and a broken last
  line in `/etc/fstab`.
- Fix (root). The fstab line must be:

```
/var/home/bazzite/Android-avd-ext4/avd.ext4 /var/mnt/android-avd ext4 loop,rw,relatime,nofail,x-systemd.requires-mounts-for=/var/home 0 0
```

  then `sudo systemctl daemon-reload && sudo systemctl start 'var-mnt-android\x2davd.mount'`.
  One-off: `sudo mount -o loop /var/home/bazzite/Android-avd-ext4/avd.ext4 /var/mnt/android-avd`.
- Never format or recreate the image: it holds the debug library.

## If the script still fails

Read the log after each step.

1. Half-started? `pgrep -af -- "-avd webnovel_api36"`, `systemctl --user status webnovel-emulator-5554`,
   `adb devices -l`. Stop a wedged one with `systemctl --user stop webnovel-emulator-5554`.
2. Profile drifted? The last `hw.gpu.mode` in `$ANDROID_AVD_HOME/webnovel_api36.avd/config.ini`
   must be `host`. With the emulator stopped, rerun `python3 scripts/emulator/configure_fold7.py`.
3. KVM: `"$ANDROID_HOME/emulator/emulator" -accel-check` must report KVM usable.
4. Disk: `df -h "$ANDROID_HOME"`. The real AVD is under `ANDROID_AVD_HOME=/mnt/android-avd/avd`;
   `~/.android/avd/webnovel_api36.avd` is a stale copy, do not edit it.
5. Host GPU crashing too (driver or emulator update): check the core dump as above, try
   `--window` once, then report the log lines and crashing library to the user. Do not keep
   relaunching.
6. Crash inside snapshot load (not GL): try `-no-snapshot-load` once.

## New machine only

Only when `avdmanager list avd` has no `webnovel_api36`. Never use this to fix an existing AVD.

```bash
IMG="system-images;android-36;google_apis;arm64-v8a"   # Apple Silicon; x86_64 on the Linux host
yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "emulator" "$IMG"
printf 'no\n' | "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd \
  -n webnovel_api36 -k "$IMG" -d pixel_9_pro_fold
python3 scripts/emulator/configure_fold7.py
scripts/emulator/start_emulator.sh
python3 scripts/emulator/initialize_fold7.py     # after first boot; see docs/qa/dev-launch.md
```

- `adb -s emulator-5554 shell dumpsys device_state` must report `CLOSED` or `OPENED`, not `DEFAULT`.
- On macOS with `ANDROID_HOME` unset, the SDK is usually `/opt/homebrew/share/android-commandlinetools`.

## Never

- `-wipe-data`, deleting `userdata-qemu.img*`, or recreating the AVD.
- `-gpu auto`, `-gpu swiftshader_indirect` or `-gpu guest` as the fix.

When you hit a new failure mode, add a section with symptoms, confirm command and fix.
