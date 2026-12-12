# Dev launch and emulator captures

Launch hooks live in the `dev-launch-screen` skill; backup seeding and the report hooks live in the `restore-library-backup` skill.

## Startup captures

- On a cold start the splash holds for up to `StartupPlanning.SPLASH_HOLD_GRACE_MS`. A `uiautomator` dump in that window lists views that are not drawn yet. Check startup and first-frame UI with screencaps, not hierarchy dumps.

## Fold7 profile

- `webnovel_api36` approximates a Galaxy Z Fold7 on the `pixel_9_pro_fold` base with Google's image, not One UI. Density and font scale are guesses, not measured on the owner's phone.
- To convert an AVD: run `scripts/emulator/configure_fold7.py` while it is stopped, cold boot, then run `scripts/emulator/initialize_fold7.py` once booted.
- Skip the second step and Android stays in the `DEFAULT` device state and stretches the inner framebuffer into the cover window. Check that `dumpsys device_state` reports `CLOSED`/`OPENED` and `wm size` changes on `emu fold` / `emu unfold`.
- Screencaps: pass the active physical display, `screencap -d <id> -p`, with the id from `dumpsys SurfaceFlinger --display-id` cross-checked against `dumpsys display`. Without `-d` it can capture the inactive screen, and its warning text ends up inside an `exec-out` PNG.
