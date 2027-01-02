"""Exercise the capture workspace on an Android emulator through ADB."""
import os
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
                 node.get("content-desc") == label or node.get("content-desc","").startswith(label + ". ")), None)


def wait_for(label):
    expires = time.monotonic() + 55
    while time.monotonic() < expires:
        try:
            tree = snapshot()
            # The system's first-run immersive tutorial covers the entire hierarchy.
            system_ids = {node.get("resource-id"): node for node in tree.iter("node")}
            prompt = system_ids.get("android:id/ok")
            if prompt is not None and "android:id/immersive_cling_title" in system_ids:
                tap_node(prompt)
                continue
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
    tap_node(wait_for(label)[1])


def tap_node(node):
    x0, y0, x1, y1 = bounds(node)
    adb("shell", "input", "tap", str((x0 + x1) // 2), str((y0 + y1) // 2))


def preview_height(tree):
    node = find(tree, "Camera preview. Tap to set a focus point.")
    if node is None:
        raise AssertionError("No viewfinder")
    _, top, _, bottom = bounds(node)
    return bottom - top


out = pathlib.Path(sys.argv[1])
package = "com.creatorcamera.test" if os.getenv("MONITOR_TEST") else "com.creatorcamera"
out.mkdir(parents=True, exist_ok=True)
for screen, density, name in [("1080x2400", "420", "wide"), ("640x1280", "320", "compact")]:
    adb("shell", "wm", "size", screen)
    adb("shell", "wm", "density", density)
    adb("shell", "am", "force-stop", package)
    adb("shell", "am", "start", "-W", "-n", f"{package}/com.creatorcamera.MainActivity")
    tree, _ = wait_for("Show camera tools")
    initial = preview_height(tree)
    assert initial > 0 and find(tree, "Record") is not None, "Capture controls unavailable"
    (out / f"{name}-capture.png").write_bytes(adb("exec-out", "screencap", "-p"))

    tap("Show camera tools")
    tree, _ = wait_for("Hide camera tools")
    assert find(tree, "Grid on") is not None or find(tree, "Grid off") is not None
    assert preview_height(tree) == initial
    assert find(tree, "Record") is not None
    (out / f"{name}-tools.png").write_bytes(adb("exec-out", "screencap", "-p"))

    tap("Hide camera tools")
    tap("Show video projects")
    tree, _ = wait_for("Hide video projects")
    assert find(tree, "+ Create Project") is not None
    assert find(tree, "Hide camera tools") is None
    assert preview_height(tree) == initial
    (out / f"{name}-projects.png").write_bytes(adb("exec-out", "screencap", "-p"))

    tap("+ Create Project")
    tree, _ = wait_for("Project name")
    entry = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
    assert entry.get("focused") == "true"
    # The keyboard resizes the dialog after focus. Close it before measuring
    # the buttons so the tap cannot land on a key and hide the validation text.
    if b"mInputShown=true" in adb("shell", "dumpsys", "input_method"):
        adb("shell", "input", "keyevent", "BACK")
    tree, _ = wait_for("Up to 48 characters")
    entry = next(node for node in tree.iter("node") if node.get("class") == "android.widget.EditText")
    buttons = {node.get("resource-id"): node for node in tree.iter("node")}
    create = buttons["android:id/button1"]
    assert bounds(entry)[3] <= bounds(create)[1], "Name and actions overlap"
    (out / f"{name}-create.png").write_bytes(adb("exec-out", "screencap", "-p"))
    tap_node(create)
    wait_for("Enter a project name")
    adb("shell", "input", "text", "Studio")
    tree, _ = wait_for("Studio")
    cancel = next(node for node in tree.iter("node") if node.get("resource-id") == "android:id/button2")
    tap_node(cancel)
    wait_for("Hide video projects")

    tap("Show project clips")
    tree, _ = wait_for("Close clips")
    assert find(tree, "Hide video projects") is None
    assert find(tree, "Link PC monitor") is not None
    assert find(tree, "Record") is None
    (out / f"{name}-clips.png").write_bytes(adb("exec-out", "screencap", "-p"))

    tap("Close clips")
    tree, _ = wait_for("Show project clips")
    assert preview_height(tree) == initial, "The viewfinder changed size"

    adb("shell", "input", "swipe", str(int(screen.split("x")[1])//2),
        str(int(screen.split("x")[0])*3//4), str(int(screen.split("x")[1])//2),
        str(int(screen.split("x")[0])//4), "250")
    wait_for("Close clips")
    adb("shell", "input", "keyevent", "4")
    wait_for("Show project clips")

print("Live preview, tools, project and clip overlays passed at both sizes.")
