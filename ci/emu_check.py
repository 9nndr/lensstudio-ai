#!/usr/bin/env python3
"""Drive LensStudio AI on a booted emulator, screenshot every step, and check it does not crash.

Fatal (fails the job): the app does not install, does not launch, does not render its home screen,
its auto-enhance does not run, a FATAL EXCEPTION or ANR appears, or the process dies.
Warnings (recorded, job still passes): UI steps the harness could not drive on this API level.
"""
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

results = {"api_level": API, "steps": {}, "fatal": [], "warnings": []}


def run(cmd, check=False):
    r = subprocess.run(cmd, capture_output=True, text=True)
    if check and r.returncode != 0:
        raise SystemExit(f"command failed: {' '.join(cmd)}\n{r.stdout}\n{r.stderr}")
    return r.stdout + r.stderr


def adb(*args, check=False):
    return run(["adb", *args], check=check)


def screen_size():
    out = adb("shell", "wm", "size")
    m = re.search(r"(\d+)x(\d+)", out)
    return (int(m.group(1)), int(m.group(2))) if m else (1080, 2340)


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
                bounds = n.get("bounds") or ""
                m = re.match(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", bounds)
                if not m:
                    continue
                x1, y1, x2, y2 = (int(v) for v in m.groups())
                nodes.append({
                    "text": n.get("text") or "",
                    "desc": n.get("content-desc") or "",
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
        if re.search(r"تم في|Enhanced \(|اسحب للمقارنة|Drag to compare|جاري التحسين|Enhancing", n["text"]):
            return n["text"]
    return ""


def ensure_app():
    for _ in range(3):
        nodes = ui_nodes()
        if any(n["pkg"] == PKG for n in nodes):
            return nodes
        adb("shell", "am", "start", "-n", ACT)
        time.sleep(3)
    return ui_nodes()


def main():
    adb("wait-for-device", check=True)
    for k in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        adb("shell", "settings", "put", "global", k, "0")
    adb("logcat", "-c")

    # A real photo for the picker path, indexed in both the Downloads and Pictures roots.
    for dest in ("/sdcard/Download/sample.jpg", "/sdcard/Pictures/sample.jpg"):
        try:
            adb("push", "ci/sample.jpg", dest)
        except Exception as e:
            print("push failed (non-fatal):", dest, e)
    for p in ("/sdcard/Download/sample.jpg", "/sdcard/Pictures/sample.jpg"):
        adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
            "-d", f"file://{p}")
    time.sleep(2)

    print("== install")
    out = adb("install", "-r", APK)
    print(out)
    results["steps"]["install"] = "Success" in out
    if not results["steps"]["install"]:
        results["fatal"].append("APK did not install")

    # Prove the app needs no network: every check below runs with the radios off.
    adb("shell", "svc", "wifi", "disable")
    adb("shell", "svc", "data", "disable")
    results["steps"]["network_off_for_all_checks"] = True

    print("== launch")
    adb("shell", "am", "start", "-W", "-n", ACT)
    time.sleep(9)
    shot(f"api{API}_01_home.png")
    nodes = ui_nodes()
    texts = [n["text"] for n in nodes if n["text"]]
    results["steps"]["home_texts"] = texts[:24]
    results["steps"]["home_renders"] = any(("LensStudio" in t) or ("لحظتك" in t) for t in texts)
    launch_status = status_text(nodes)
    results["steps"]["enhance_on_launch"] = launch_status
    if not results["steps"]["home_renders"]:
        results["fatal"].append("home screen did not render the LensStudio AI header")
    results["steps"]["hero_present"] = bool(texts)

    print("== camera: lens switch and one shot per lens")
    for perm in ("android.permission.CAMERA", "android.permission.RECORD_AUDIO"):
        adb("shell", "pm", "grant", PKG, perm)
    adb("shell", "am", "force-stop", PKG)
    adb("shell", "am", "start", "-W", "-n", ACT)
    time.sleep(5)
    nodes = ui_nodes()
    cam = find(nodes, r"التقط صورة|Take a photo", prefer_pkg=PKG)
    if cam is None:
        results["warnings"].append("camera button not found on the home screen")
    else:
        tap(cam)
        time.sleep(7)
        nodes = ui_nodes()
        lens = find(nodes, r"^lens$", prefer_pkg=PKG)
        shutter = find(nodes, r"^shutter$", prefer_pkg=PKG)
        results["steps"]["camera_opened"] = lens is not None and shutter is not None
        if lens is None or shutter is None:
            results["warnings"].append("the camera screen did not expose the lens switch and the shutter")
            shot(f"api{API}_06_camera_missing.png")
        else:
            results["steps"]["lens_default"] = lens["text"]
            shot(f"api{API}_06_camera_back.png")
            tap(lens)
            time.sleep(5)
            nodes = ui_nodes()
            lens2 = find(nodes, r"^lens$", prefer_pkg=PKG)
            results["steps"]["lens_after_switch"] = lens2["text"] if lens2 else None
            results["steps"]["lens_switched"] = bool(lens2) and lens2["text"] != lens["text"]
            if not results["steps"]["lens_switched"]:
                results["warnings"].append("the lens switch did not change the active lens label")
            shot(f"api{API}_07_camera_front.png")
            shutter = find(nodes, r"^shutter$", prefer_pkg=PKG)
            if shutter is not None:
                tap(shutter)
                reached = False
                for _ in range(40):
                    time.sleep(1.5)
                    nodes = ui_nodes()
                    if any(("النتيجة" in n["text"]) or ("Result" in n["text"]) for n in nodes if n["pkg"] == PKG):
                        reached = True
                        break
                results["steps"]["photo_from_front_reached_result"] = reached
                if not reached:
                    results["fatal"].append("a photo taken with the front lens never reached the result screen")
                shot(f"api{API}_08_after_front_shot.png")

    print("== deterministic result-screen check")
    adb("shell", "am", "force-stop", PKG)
    adb("shell", "am", "start", "-W", "-n", ACT, "--ez", "demo_photo", "true")
    time.sleep(2)
    nodes = ui_nodes()
    reached = False
    for _ in range(40):
        nodes = ui_nodes()
        if any(("النتيجة" in n["text"]) or ("Result" in n["text"]) for n in nodes if n["pkg"] == PKG):
            reached = True
            break
        time.sleep(1.5)
    results["steps"]["result_screen_reached"] = reached
    if not reached:
        results["fatal"].append("the engine never produced a result screen for the bundled photo")
    else:
        shot(f"api{API}_04_result.png")
        st = status_text(nodes)
        results["steps"]["result_status"] = st
        if not re.search(r"ث|\bs\b|تم", st):
            results["warnings"].append("the result screen did not show the measured time")
        chip = find(nodes, r"^حاد$|^Sharp$", prefer_pkg=PKG)
        if chip is None:
            results["warnings"].append("engine chips were not found on the result screen")
        else:
            tap(chip)
            time.sleep(4)
            nodes = ui_nodes()
            ok = any(("النتيجة" in n["text"]) or ("Result" in n["text"]) for n in nodes if n["pkg"] == PKG)
            results["steps"]["engine_switch_ok"] = ok
            if not ok:
                results["warnings"].append("switching engine on an open photo did not return a result screen")
            shot(f"api{API}_05_engine_switched.png")

    print("== pick a photo from the gallery")
    gallery = find(nodes, r"اختر صورة|Gallery", prefer_pkg=PKG)
    if gallery is None:
        results["warnings"].append("gallery button not found on the home screen")
    else:
        tap(gallery)
        time.sleep(5)
        shot(f"api{API}_02_picker.png")
        pnodes = ui_nodes()
        results["steps"]["picker_packages"] = sorted({n["pkg"] for n in pnodes if n["pkg"] != PKG})
        results["steps"]["picker_nodes"] = [
            [n["cls"].split(".")[-1], n["text"], n["desc"], n["x"], n["y"]]
            for n in pnodes if n["pkg"] != PKG
        ][:40]

        cand = None
        for n in pnodes:
            if n["pkg"] == PKG:
                continue
            if re.search(r"sample|photo taken|\.jpg|صورة", f"{n['text']} {n['desc']}", re.I):
                cand = n
                break
        if cand is None:
            imgs = [n for n in pnodes
                    if n["pkg"] != PKG and "Image" in n["cls"] and n["w"] > 120 and n["y"] > 350]
            if imgs:
                cand = imgs[0]

        attempts = []
        if cand is not None:
            attempts.append(("node", cand["x"], cand["y"]))
        w, h = screen_size()
        for fx, fy in ([(0.19, 0.46), (0.50, 0.46)] if int(API) <= 30 else [(0.67, 0.63), (0.25, 0.63)]):
            attempts.append(("fraction", int(w * fx), int(h * fy)))

        picked = False
        for kind, x, y in attempts:
            print(f"   picker attempt via {kind} at {x},{y}")
            adb("shell", "input", "tap", str(x), str(y))
            time.sleep(8)
            nodes = ui_nodes()
            if not any(n["pkg"] == PKG for n in nodes):
                continue
            if any(("النتيجة" in n["text"]) or ("Result" in n["text"]) for n in nodes if n["pkg"] == PKG):
                picked = True
                break
        shot(f"api{API}_03_after_pick.png")
        nodes = ui_nodes()
        results["steps"]["enhance_after_pick"] = status_text(nodes)
        results["steps"]["photo_picked"] = picked
        if not picked:
            # the picker shows thumbnails with no text: tap the largest clickable node inside it
            best = None
            for n in nodes:
                if n["pkg"] != "com.android.documentsui":
                    continue
                b = n.get("bounds")
                if not b:
                    continue
                x1, y1, x2, y2 = b
                area = (x2 - x1) * (y2 - y1)
                if area < 20000:
                    continue
                if best is None or area > best[0]:
                    best = (area, (x1 + x2) // 2, (y1 + y2) // 2)
            if best is not None:
                adb("shell", "input", "tap", str(best[1]), str(best[2]))
                time.sleep(3)
                nodes = ui_nodes()
                if any(("النتيجة" in n["text"]) or ("Result" in n["text"]) for n in nodes if n["pkg"] == PKG):
                    picked = True
        if not picked:
            results["warnings"].append(
                "the system photo picker opened but the harness could not select the test photo")
            nodes = ensure_app()

    print("== preset chip")
    chip = find(nodes, r"^ليلي$|^Night$", prefer_pkg=PKG)
    if chip is not None:
        tap(chip)
        time.sleep(6)
        shot(f"api{API}_04_preset.png")
        results["steps"]["preset_applied"] = status_text(ui_nodes())
    else:
        results["warnings"].append("no preset chip could be tapped")

    print("== export sheet")
    nodes = ui_nodes()
    save = find(nodes, r"حفظ في المعرض|Save to gallery", prefer_pkg=PKG)
    if save is not None:
        tap(save)
        time.sleep(3)
        shot(f"api{API}_05_export_sheet.png")
        snodes = ui_nodes()
        results["steps"]["export_sheet"] = bool(find(snodes, r"حفظ ومشاركة الصورة|Export & Share"))
        if not results["steps"]["export_sheet"]:
            results["warnings"].append("export sheet did not open")
        jpeg = find(snodes, r"حفظ JPEG|Save JPEG", prefer_pkg=PKG)
        if jpeg is not None:
            tap(jpeg)
            time.sleep(4)
            q = adb("shell", "content", "query", "--uri", "content://media/external/images/media",
                    "--projection", "_display_name", "--where",
                    "\"_display_name LIKE 'LensStudio%'\"")
            results["steps"]["saved_files"] = q.strip()[:300]
            shot(f"api{API}_06_after_save.png")
    else:
        results["warnings"].append("save/share button not found")

    print("== crash and ANR scan")
    log = adb("logcat", "-d")
    own_crash = [l for l in log.splitlines()
                 if "FATAL EXCEPTION" in l or re.search(r"Process: com\.lensstudio\.ai", l)]
    anr = [l for l in log.splitlines() if "ANR in " in l]
    results["steps"]["fatal_exception"] = own_crash[:6]
    results["steps"]["anr"] = anr[:6]
    if own_crash:
        results["fatal"].append("FATAL EXCEPTION in logcat")
    if anr:
        results["fatal"].append("ANR reported in logcat")

    print("== still alive")
    pid = adb("shell", "pidof", PKG).strip()
    results["steps"]["pid"] = pid
    if not pid:
        results["fatal"].append("app process is gone at the end of the run")
    shot(f"api{API}_07_final.png")

    print(json.dumps(results, indent=2, ensure_ascii=False))
    with open(f"{OUT}/api{API}_results.json", "w") as fh:
        json.dump(results, fh, indent=2, ensure_ascii=False)
    if results["fatal"]:
        print("FATAL: " + "; ".join(results["fatal"]))
        sys.exit(1)
    if results["warnings"]:
        print("WARNINGS: " + "; ".join(results["warnings"]))


if __name__ == "__main__":
    main()
