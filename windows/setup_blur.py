"""Install the optional, local Windows blur editor beside Creator Monitor."""
import hashlib
from pathlib import Path
import subprocess
import sys
import urllib.request
import venv


runtime = Path(__file__).resolve().parent / "blur"
model = runtime / "portrait.pt"
url = "https://github.com/PeterL1n/RobustVideoMatting/releases/download/v1.0.0/rvm_mobilenetv3_fp16.torchscript"
digest = "847a8b5139498afbf7abde9cc347b41030540f6498db593a0e3d9dde1eccdd96"


def install():
    if sys.version_info[:2] != (3, 12) or sys.maxsize < 2**32:
        sys.exit("Run this setup with 64-bit Python 3.12 for Windows.")
    import tkinter  # Check that the Python installation includes the editor UI.

    venv.create(runtime, with_pip=True)
    python = runtime / "Scripts" / "python.exe"
    pip = [python, "-m", "pip", "install", "--no-cache-dir"]
    subprocess.run([*pip, "torch==2.7.1+cu128", "--index-url", "https://download.pytorch.org/whl/cu128"], check=True)
    subprocess.run([*pip, "av==16.1.0", "numpy==2.2.6", "pillow==12.1.1", "sounddevice==0.5.2"], check=True)
    temp = model.with_suffix(".download")
    urllib.request.urlretrieve(url, temp)
    if hashlib.sha256(temp.read_bytes()).hexdigest() != digest:
        sys.exit("The portrait model checksum failed. Run setup again.")
    temp.replace(model)
    print("Ready. Open Background blur in Creator Monitor.")


if __name__ == "__main__":
    install()
