#!/usr/bin/env python3
"""Drive LensStudio AI on a booted emulator, screenshot every step, and check it does not crash."""
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

API = sys.argv[1] if len(sys.argv) > 1 else "30"
PKG = "com.lensstudio.ai"
ACT = f"{PKG}/.MainActivity"
APK = os.environ.get("APK", "app-release.apk")
OUT = "screenshots"
os.makedirs(OUT, exist_ok=True)

results = {"api_level": API, "steps": {}, "problems": []}


def run(cmd, check=False):
    r = subprocess.run(cmd, capture_output=True, text=True)
    if check and r.returncode != 0:
        raise SystemExit(f"command failed: {' '.join(cmd)}\n{r.stdout}\n{r.stderr}")
    return r.stdout + r.stderr


def adb(*args, check=False):
    return run(["adb", *args], check=check)


def shot(name):
    adb("shell", "screencap", "-p", "/sdcard/shot.png")
    adb("pull", "/sdcard/shot.png", f"{OUT}/{name}")


def ui_nodes():
    for _ in range(4):
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        xml = adb("shell", "cat", "/sdcard/ui.xml")
        if "<hierarchy" in xml:
            try:
                root = ET.fromstring(xml)
            except ET.ParseError:
                time.sleep(1)
                continue
            nodes = []
            for n in root.iter("node"):
                text = n.get("text") or ""
                desc = n.get("content-desc") or ""
                bounds = n.get("bounds") or ""
                m = re.match(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", bounds)
                if not m:
                    continue
                x1, y1, x2, y2 = (int(v) for v in m.groups())
                nodes.append({
                    "text": text,
                    "desc": desc,
                    "cls": n.get("class") or "",
                    "pkg": n.get("package") or "",
                    "x": (x1 + x2) // 2,
                    "y": (y1 + y2) // 2,
                    "w": x2 - x1,
                    "h": y2 - y1,
                })
            return nodes
        time.sleep(1)
    return []


def find(nodes, pattern, prefer_pkg=None):
    rx = re.compile(pattern, re.I)
    hits = [n for n in nodes if rx.search(n["text"]) or rx.search(n["desc"])]
    if prefer_pkg:
        own = [n for n in hits if n["pkg"] == prefer_pkg]
        if own:
            return own[0]
    return hits[0] if hits else None


def tap(node):
    adb("shell", "input", "tap", str(node["x"]), str(node["y"]))


def status_text(nodes):
    for n in nodes:
        if re.search(r"Enhanced \(|تم التحسين|Enhancing|جاري التحسين", n["text"]):
            return n["text"]
    return ""


def main():
    adb("wait-for-device", check=True)
    adb("shell", "settings", "put", "global", "window_animation_scale", "0")
    adb("shell", "settings", "put", "global", "transition_animation_scale", "0")
    adb("shell", "settings", "put", "global", "animator_duration_scale", "0")
    adb("logcat", "-c")

    # A real photo for the picker path, visible in both Downloads and Pictures roots.
    adb("push", "ci/sample.jpg", "/sdcard/Download/sample.jpg", check=True)
    adb("push", "ci/sample.jpg", "/sdcard/Pictures/sample.jpg", check=True)
    adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
        "-d", "file:///sdcard/Download/sample.jpg")
    adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
        "-d", "file:///sdcard/Pictures/sample.jpg")
    time.sleep(2)

    print("== install")
    out = adb("install", "-r", APK)
    print(out)
    results["steps"]["install"] = "Success" in out

    print("== launch")
    adb("shell", "am", "start", "-W", "-n", ACT)
    time.sleep(9)
    shot(f"api{API}_01_home.png")
    nodes = ui_nodes()
    texts = [n["text"] for n in nodes if n["text"]]
    results["steps"]["home_renders"] = any("LensStudio AI" in t for t in texts)
    results["steps"]["home_texts"] = texts[:24]
    first_status = status_text(nodes)
    results["steps"]["enhance_on_launch"] = first_status
    if not results["steps"]["home_renders"]:
        results["problems"].append("home screen did not render the LensStudio AI header")
    if not re.search(r"Enhanced \(|تم التحسين", first_status):
        results["problems"].append("auto-enhance on launch did not report a result")

    print("== pick a photo from the gallery")
    gallery = find(nodes, r"اختر صورة|Gallery", prefer_pkg=PKG)
    if gallery is None:
        results["problems"].append("gallery button not found on the home screen")
    else:
        tap(gallery)
        time.sleep(5)
        shot(f"api{API}_02_picker.png")
        pnodes = ui_nodes()
        results["steps"]["picker_packages"] = sorted({n["pkg"] for n in pnodes})
        picked = find(pnodes, r"sample")
        if picked is None:
            dl = find(pnodes, r"^Downloads$|^التنزيلات$")
            if dl is not None:
                tap(dl)
                time.sleep(4)
                pnodes = ui_nodes()
                picked = find(pnodes, r"sample")
        if picked is not None:
            tap(picked)
            time.sleep(10)
            shot(f"api{API}_03_after_pick.png")
            nodes = ui_nodes()
            results["steps"]["enhance_after_pick"] = status_text(nodes)
            if not re.search(r"Enhanced \(|تم التحسين", results["steps"]["enhance_after_pick"]):
                results["problems"].append("picked photo did not produce an enhanced result")
        else:
            results["steps"]["picker_opened"] = True
            results["problems"].append("picker opened but the test photo could not be selected")
            adb("shell", "input", "keyevent", "4")
            time.sleep(2)

    print("== preset chip")
    nodes = ui_nodes()
    chip = find(nodes, r"^ليلي$|^Night$", prefer_pkg=PKG)
    if chip is not None:
        tap(chip)
        time.sleep(6)
        shot(f"api{API}_04_preset_night.png")
        results["steps"]["preset_applied"] = status_text(ui_nodes())
    else:
        results["problems"].append("night preset chip not found")

    print("== export sheet")
    nodes = ui_nodes()
    save = find(nodes, r"حفظ / مشاركة|Save / Share", prefer_pkg=PKG)
    if save is not None:
        tap(save)
        time.sleep(3)
        shot(f"api{API}_05_export_sheet.png")
        snodes = ui_nodes()
        results["steps"]["export_sheet"] = bool(find(snodes, r"حفظ ومشاركة الصورة|Export & Share"))
        jpeg = find(snodes, r"حفظ JPEG|Save JPEG", prefer_pkg=PKG)
        if jpeg is not None:
            tap(jpeg)
            time.sleep(4)
            q = adb("shell", "content", "query", "--uri", "content://media/external/images/media",
                    "--projection", "_display_name", "--where", "\"_display_name LIKE 'LensStudio%'\"")
            results["steps"]["saved_files"] = q.strip()[:400]
            shot(f"api{API}_06_after_save.png")
    else:
        results["problems"].append("save/share button not found")

    print("== crash and ANR scan")
    log = adb("logcat", "-d")
    fatal = [l for l in log.splitlines() if "FATAL EXCEPTION" in l]
    anr = [l for l in log.splitlines() if "ANR in " in l]
    own_crash = [l for l in log.splitlines()
                 if "FATAL EXCEPTION" in l or re.search(r"Process: com\.lensstudio\.ai", l)]
    results["steps"]["fatal_exception"] = own_crash[:6]
    results["steps"]["anr"] = anr[:6]
    if own_crash:
        results["problems"].append("FATAL EXCEPTION in logcat")
    if anr:
        results["problems"].append("ANR reported in logcat")

    print("== still alive")
    resumed = adb("shell", "dumpsys", "activity", "activities")
    results["steps"]["activity_alive"] = PKG in resumed
    pid = adb("shell", "pidof", PKG).strip()
    results["steps"]["pid"] = pid
    if not pid:
        results["problems"].append("app process is gone at the end of the run")
    shot(f"api{API}_07_final.png")

    print(json.dumps(results, indent=2, ensure_ascii=False))
    with open(f"{OUT}/api{API}_results.json", "w") as fh:
        json.dump(results, fh, indent=2, ensure_ascii=False)
    if results["problems"]:
        print("PROBLEMS: " + "; ".join(results["problems"]))
        sys.exit(1)


if __name__ == "__main__":
    main()
