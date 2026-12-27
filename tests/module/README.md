# Module lifecycle checks

Run `sh tests/module/lifecycle.sh module` from the repository root. The fixture
uses temporary ROM, module and state directories. It simulates the files a
backend would expose, rejects calls to mount tools and mocks Android services
and SELinux operations. It also runs under Android's shell with a writable
temporary directory as the second argument. Run on a filesystem that supports
symbolic links to cover both partition layouts.

## Device checks

The test ZIP keeps versionCode 156. Install the rebuilt **module-only**
`xgoogle/src/main/assets/xapps-module.zip` manually over the current module
and reboot fully to retire any mounts from the previous boot. Record the ROM,
root manager and mount backend versions for each run.

1. Start with KernelSU and Hybrid Mount on a Qualcomm phone. Inspect
   `/data/adb/modules/xapps/audio/manifest`. Each row after the header has
   the original SHA-256, expected SHA-256 and relative path. Only changed
   files should appear in the module's system tree. Compare the last digest
   to the file under `/proc/1/root/` at that path. Check `audio-state` in the
   module directory for `prepared:N` or `already-enabled`.
2. On Android 17, test screen-off "Hey Google" before and after repeated
   audio service restarts and a second reboot. Compare relevant entries in
   `/proc/1/mountinfo` and the audio service's mount namespace each time.
   The backend may use mounts. The count should stay stable and XApps
   should have no watcher. Toggle hardware DSP off and on without rebooting.
3. Repeat with Magisk and APatch. With no backend or an unsupported
   partition, expect the original files there, `not-loaded` for a required
   patch, and no XApps fallback. On MediaTek and XRING check that no PAL
   overlay appears and native enrollment still works.
4. On meta-overlayfsx, compare a baseline without XApps with the test ZIP
   on the same ROM. Leave Game Turbo Super Resolution off first. Launch
   Chrome and Edge, load a WebView, exercise GPU rendering, and check for
   renderer crashes. Repeat with the feature on where supported. Record
   backend settings and any crash logs against [#6](https://github.com/Leekin2/XApps/issues/6).
5. Disable the module, reboot, then uninstall and reboot. Verify that the
   original files are visible again, unrelated modules still work and
   pre-existing Android Auto and Live Caption role holders are unchanged.
