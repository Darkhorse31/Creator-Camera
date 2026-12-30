"""Exercise the capture workspace on an Android emulator through ADB."""
import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


def adb(*args, timeout=30):
    return subprocess.check_output(["adb", *args], timeout=timeout)


def snapshot():
    adb("shell", "uiautomator", "dump", "/sdcard/studio.xml")
    return ET.fromstring(adb("shell", "cat", "/sdcard/studio.xml"))


def find(tree, label):
    return next((node for node in tree.iter("node") if node.get("text") == label or
                 node.get("content-desc") == label), None)


def wait_for(label):
    expires = time.monotonic() + 55
    while time.monotonic() < expires:
        try:
            tree = snapshot()
            node = find(tree, label)
            if node is not None:
                return tree, node
        except (subprocess.SubprocessError, ET.ParseError):
            pass
        time.sleep(1)
    raise AssertionError(f"Could not find {label!r}")


def bounds(node):
    return tuple(map(int, re.findall(r"\d+", node.get("bounds", ""))))


def tap(label):
    _, node = wait_for(label)
    x0, y0, x1, y1 = bounds(node)
    adb("shell", "input", "tap", str((x0 + x1) // 2), str((y0 + y1) // 2))


def preview_height(tree):
    node = find(tree, "Camera preview. Tap to set a focus point.")
    if node is None:
        raise AssertionError("No viewfinder")
    _, top, _, bottom = bounds(node)
    return bottom - top


out = pathlib.Path(sys.argv[1])
out.mkdir(parents=True, exist_ok=True)
for screen, density, name in [("1080x2400", "420", "wide"), ("640x1280", "320", "compact")]:
    adb("shell", "wm", "size", screen)
    adb("shell", "wm", "density", density)
    adb("shell", "am", "force-stop", "com.creatorcamera")
    adb("shell", "am", "start", "-W", "-n", "com.creatorcamera/.MainActivity")
    tree, _ = wait_for("Show camera tools")
    initial = preview_height(tree)
    assert initial > 0 and find(tree, "Record") is not None, "Capture controls unavailable"
    (out / f"{name}-capture.png").write_bytes(adb("exec-out", "screencap", "-p"))

    tap("Show camera tools")
    tree, _ = wait_for("Hide camera tools")
    assert find(tree, "Grid on") is not None
    assert 0 < preview_height(tree) < initial
    (out / f"{name}-tools.png").write_bytes(adb("exec-out", "screencap", "-p"))

    tap("Show project clips")
    tree, _ = wait_for("Hide project clips")
    assert find(tree, "Show camera tools") is not None
    assert find(tree, "Grid on") is None, "Both trays were visible"
    assert find(tree, "Create a project to group your clips.") is not None
    (out / f"{name}-clips.png").write_bytes(adb("exec-out", "screencap", "-p"))

    tap("Hide project clips")
    tree, _ = wait_for("Show project clips")
    assert preview_height(tree) == initial, "Collapsed tray did not restore the viewfinder"

print("Capture layout and mutually exclusive Tools and Clips passed at both sizes.")
