#!/usr/bin/env python3
"""Run the built isolated launcher Notes suite and retain its APKs for the next run."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import threading
import time

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "com.jeerovan.comfer.feedqa"
RUNNER = PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"
CLASSES = ",".join("com.jeerovan.comfer." + name for name in (
    "LauncherFirstNotesMergeTest", "notes.FirstNotesMergeTest",
    "notes.NotesMigrationTest", "DatabasePackagingTest",
))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", help="ADB serial of the test device")
    args = parser.parse_args()
    sdk = Path(os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
               or "/Volumes/JS/Android/sdk")
    adb = [str(sdk / "platform-tools/adb"), "-s", args.serial]
    apk_dir = ROOT / "app/build/outputs/apk"
    aapt = max((p for p in (sdk / "build-tools").glob("*/aapt")
                if re.fullmatch(r"\d+(\.\d+)*", p.parent.name)),
               key=lambda p: tuple(map(int, p.parent.name.split("."))))

    def device(*args):
        return subprocess.check_output([*adb, *args], text=True, timeout=240)

    def installed_hash(name):
        if "package:" + name not in device("shell", "pm", "list", "packages", name).splitlines():
            return None
        paths = device("shell", "pm", "path", name).splitlines()
        base = next(path.removeprefix("package:") for path in paths if path.endswith("/base.apk"))
        return device("shell", "sha256sum", base).split()[0]

    packages = [
        (PACKAGE, apk_dir / "notificationTest/app-notificationTest.apk"),
        (PACKAGE + ".test", apk_dir / "androidTest/notificationTest/app-notificationTest-androidTest.apk"),
    ]
    for name, apk in packages:
        badging = subprocess.check_output([aapt, "dump", "badging", apk], text=True)
        if not badging.startswith(f"package: name='{name}' "):
            raise RuntimeError(f"Expected isolated package {name} in {apk}")
    for name, apk in packages:
        digest = hashlib.sha256(apk.read_bytes()).hexdigest()
        if installed_hash(name) == digest:
            print("Reusing", name, flush=True)
            continue
        print("Updating", name, flush=True)
        device("install", "-r", "-t", str(apk))
        if installed_hash(name) != digest:
            raise RuntimeError(f"Installed APK did not match {name}")

    # This suite enrolls a fresh fixture owner and asserts the Notes database starts empty.
    if device("shell", "pm", "clear", PACKAGE).strip() != "Success":
        raise RuntimeError("Could not reset isolated test data")
    component = PACKAGE + "/androidx.activity.ComponentActivity"
    since = device("shell", 'date "+%m-%d %H:%M:%S.000"').strip()
    finished = threading.Event()

    def foreground_test_host():
        # MIUI can accept the instrumentation launch while leaving the test activity behind Home.
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline and not finished.wait(1):
            events = device("logcat", "-d", "-T", since, "-s", "ActivityTaskManager:I")
            if any("START u0" in line and component in line for line in events.splitlines()):
                activities = device("shell", "dumpsys", "activity", "activities")
                if not any("mResumedActivity:" in l and PACKAGE + "/" in l for l in activities.splitlines()):
                    device("shell", "am", "start", "-a", "android.intent.action.MAIN", "-c",
                           "android.intent.category.LAUNCHER", "-n", component, "-f", "0x10008000")
                return

    if device("shell", "getprop", "ro.miui.ui.version.name").strip():
        threading.Thread(target=foreground_test_host, daemon=True).start()
    try:
        result = device("shell", "am", "instrument", "-w", "-r",
                        "-e", "isolatedNotes", "1", "-e", "class", CLASSES, RUNNER)
    finally:
        finished.set()
    if not re.search(r"^OK \(\d+ tests?\)$", result, re.MULTILINE) or re.search(
            r"^INSTRUMENTATION_STATUS_CODE: -[34]$", result, re.MULTILINE):
        raise RuntimeError(result)
    print(re.search(r"^OK \(\d+ tests?\)$", result, re.MULTILINE).group())


if __name__ == "__main__":
    main()
