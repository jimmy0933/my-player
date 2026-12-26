#!/usr/bin/env python3
"""The release APK, used from outside like a person does: R8 leaves out what it takes for unused, and
unit tests cannot see that. Needs adb with root (an emulator without Play Store) and ffmpeg."""
import json, os, re, subprocess, sys, time
import xml.etree.ElementTree as ET

APP, OUT, APK = "com.jimmy0933.myplayer", "device-out", "app/build/outputs/apk/release/app-release.apk"
CLIP, PHOTO = "Movies/Trip/clip.mp4", "Pictures/Trip/photo.jpg"


def adb(*args, raw=False, text=None):
    out = subprocess.run(["adb", *args], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=90,
                         input=text.encode() if text is not None else None).stdout
    return out if raw else out.decode("utf-8", "replace")


def nodes():
    text = adb("exec-out", "uiautomator", "dump", "/dev/tty")
    start, end = text.find("<?xml"), text.rfind("</hierarchy>")
    if start < 0 or end < 0: return []  # the screen never stood still; asked again
    return list(ET.fromstring(text[start:end + 12].encode()).iter("node"))


def label(node): return node.get("text") or node.get("content-desc") or ""


def wait(what, get, seconds=60):
    end = time.time() + seconds
    while time.time() < end:
        found = get()
        if isinstance(found, ET.Element) or found: return found  # an element without children counts as false
        time.sleep(0.7)
    raise AssertionError("not seen: " + what + "; on the screen: " + " | ".join(filter(None, map(label, nodes()))))


def seen(pattern, seconds=60):
    return wait(pattern, lambda: next((n for n in nodes() if re.search(pattern, label(n))), None), seconds)


def press(pattern, milliseconds=0):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", seen(pattern).get("bounds")))
    x, y = str((x1 + x2) // 2), str((y1 + y2) // 2)
    if milliseconds: adb("shell", "input", "swipe", x, y, x, y, str(milliseconds))
    else: adb("shell", "input", "tap", x, y)


def back(): adb("shell", "input", "keyevent", "BACK")


def start(*args): adb("shell", "am", "start", "-W", "-n", APP + "/.MainActivity", *args)


def log(): return adb("logcat", "-d", "-s", "MyPlayer")


def picture():
    """The middle of the screen."""
    raw = adb("exec-out", "screencap", raw=True)
    width, height = int.from_bytes(raw[:4], "little"), int.from_bytes(raw[4:8], "little")
    head = len(raw) - width * height * 4
    return b"".join(raw[head + (y * width + width // 4) * 4: head + (y * width + width * 3 // 4) * 4]
                    for y in range(height * 45 // 100, height * 55 // 100, 4))


def plays():
    time.sleep(3)
    # A busy emulator may need longer for the first frame.
    wait("a picture", lambda: len(set(picture())) > 20, 20)
    one = picture()
    time.sleep(1.5)
    two = picture()
    assert sum(a != b for a, b in zip(one, two)) > len(one) // 200, "the picture stands still"


def folders():
    """Opens in the folder tab, at the first level."""
    start()
    press("^Movies$")
    press("^Trip$")
    seen(r"^clip\.mp4$")


def video():
    press(r"^clip\.mp4$")
    plays()
    # The controls are gone by now, and with them what keeps the screen from standing still.
    time.sleep(4)
    shown = wait("a quiet screen", nodes)
    assert not any(label(n) == "更多功能" for n in shown), "the player did not open"
    back()
    seen("^更多功能$")


def photo():
    press("^照片$")
    press(r"^photo\.jpg$")
    seen("^返回相簿$")
    assert len(set(picture())) > 20, "nothing but black"
    back()
    seen("^更多功能$")


def select():
    """A long press selects; delete, copy and move are at the top."""
    press("^影片$")
    press(r"^clip\.mp4$", 900)
    seen("^刪除已選影片或照片$")
    press("^選取操作$")
    seen("^複製選取（1）$")
    seen("^移動選取（1）$")
    back()
    press("^退出多選$")
    seen("^更多功能$")


def settings():
    press("^更多功能$")
    press("^設定$")
    size = [int(n) for n in re.findall(r"\d+", adb("shell", "wm", "size"))]
    # The page is longer than the screen. Dragged at the very edge, where no slider is.
    for text in "^進度條自動隱藏$", "^媒體管理權限$", "^版本 ":
        for _ in range(8):
            if any(re.search(text, label(n)) for n in nodes()): break
            adb("shell", "input", "swipe", "12", str(size[1] * 7 // 10), "12", str(size[1] * 4 // 10), "500")
        else: seen(text, 1)
    back()
    seen("^更多功能$")


def external():
    """Opened by another app: straight to the player, and back to that app."""
    row = adb("shell", "content", "query", "--uri", "content://media/external/video/media", "--projection", "_id:_display_name")
    number = re.search(r"_id=(\d+), _display_name=clip\.mp4", row).group(1)
    adb("shell", "am", "force-stop", APP)
    start("-a", "android.intent.action.VIEW", "-t", "video/mp4", "-d", "content://media/external/video/media/" + number)
    plays()
    back()
    wait("the other app", lambda: APP not in "".join(
        re.findall(r"topResumedActivity=.*", adb("shell", "dumpsys", "activity", "activities"))), 20)


def background():
    """Continues a saved download list: Android starts that job by the name of its class. One file is
    on the phone already, for the other there is no account; no Google is needed for either."""
    def entry(name, size): return json.dumps(
        {"uri": "https://www.googleapis.com/drive/v3/files/" + name, "name": name, "mime": "video/mp4", "size": size,
         "path": "Movies/Trip/", "video": True, "date": 1, "duration": 1, "account": ""})
    adb("shell", "am", "force-stop", APP)
    prefs = "/data/data/" + APP + "/shared_prefs/my_player_preferences.xml"
    root = ET.fromstring(adb("exec-out", "cat", prefs))
    queue = ET.SubElement(root, "set", name="cloud_restore_queue")
    for text in entry("clip.mp4", os.path.getsize(OUT + "/clip.mp4")), entry("missing.mp4", 5): ET.SubElement(queue, "string").text = text
    adb("shell", "cat > " + prefs, text=ET.tostring(root, encoding="unicode"))
    start()
    line = wait("the end of the job", lambda: re.search(r"CloudRestoreWorker.*結束：.*", log()), 90).group(0)
    assert "成功 0，略過 1，失敗 1 / 2，佇列剩 1" in line, line
    assert "無法以前景服務執行" not in log(), "no foreground service"
    # A changed network choice reaches the download that waits for its next try.
    press("^更多功能$")
    press("^設定$")
    press("^只用 Wi-Fi 備份和下載$")
    seen("^沒有 Wi-Fi 時暫停")
    time.sleep(5)
    runs = log().count("CloudRestoreWorker: 結束")
    press("^只用 Wi-Fi 備份和下載$")
    seen("^目前也會使用行動網路$")
    wait("another run", lambda: log().count("CloudRestoreWorker: 結束") > runs, 60)


def main():
    os.makedirs(OUT, exist_ok=True)
    print(adb("root"))
    time.sleep(3)
    adb("wait-for-device")
    subprocess.check_call(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30", "-f", "lavfi", "-i", "sine=440",
        "-t", "60", "-c:v", "libx264", "-preset", "veryfast", "-profile:v", "high", "-pix_fmt", "yuv420p", "-c:a", "aac", OUT + "/clip.mp4"])
    subprocess.check_call(["ffmpeg", "-v", "error", "-y", "-i", OUT + "/clip.mp4", "-frames:v", "1", OUT + "/photo.jpg"])
    for path in CLIP, PHOTO:
        adb("shell", "mkdir", "-p", "/sdcard/" + os.path.dirname(path))
        adb("push", OUT + "/" + os.path.basename(path), "/sdcard/" + path)
        print(adb("shell", "content", "call", "--uri", "content://media", "--method", "scan_file", "--arg", "/storage/emulated/0/" + path))
    print(adb("install", APK))
    for name in "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_VISUAL_USER_SELECTED", "POST_NOTIFICATIONS":
        adb("shell", "pm", "grant", APP, "android.permission." + name)
    adb("shell", "settings", "put", "secure", "immersive_mode_confirmations", "confirmed")
    adb("logcat", "-G", "16M")
    adb("logcat", "-c")
    failed = 0
    for step in folders, video, photo, select, settings, external, background:
        name = step.__name__
        try:
            step()
            print("PASSED", name)
        except Exception as e:
            failed = 1
            print("FAILED", name, type(e).__name__, e)
            with open(OUT + "/" + name + ".xml", "w") as f: f.write(adb("exec-out", "uiautomator", "dump", "/dev/tty"))
            broken = True
        else: broken = False
        with open(OUT + "/" + name + ".png", "wb") as f: f.write(adb("exec-out", "screencap", "-p", raw=True))
        if broken:  # the next step starts in the gallery all the same
            adb("shell", "am", "force-stop", APP)
            start()
    full = adb("logcat", "-d")
    with open(OUT + "/logcat.txt", "w") as f: f.write(full)
    crash = re.search(r"FATAL EXCEPTION.*\n.*Process: " + re.escape(APP) + r"(.*\n){12}", full)
    if crash: print("FAILED crash\n" + crash.group(0))
    return 1 if failed or crash else 0


if __name__ == "__main__":
    sys.stdout.reconfigure(line_buffering=True)
    sys.exit(main())
