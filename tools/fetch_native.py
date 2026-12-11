#!/usr/bin/env python3
"""Fetch the exact native source used for this release; never overwrite an existing checkout."""
import hashlib
from pathlib import Path
import shutil
import tempfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
COMMIT = dict(line.strip().split("=", 1) for line in (ROOT / "native-dependency.properties").read_text().splitlines() if "=" in line)["llama.cpp.commit"]
SHA256 = "a0e5d94fd543b4ecfbd1491dd1142ab2000e5c3c7133c3f0cf5629e0b16c636d"
DEST = ROOT / "app/src/main/cpp/llama.cpp"
def main():
    if DEST.exists():
        marker = DEST / ".ophelia-commit"
        if marker.exists() and marker.read_text().strip() == COMMIT:
            print("Native source already verified:", COMMIT)
            return
        raise SystemExit("Native directory already exists. Keep it intact; use a clean checkout or verify its commit manually.")
    with tempfile.TemporaryDirectory(prefix="ophelia-native-", dir=DEST.parent) as temp:
        archive = Path(temp) / "native.zip"
        urllib.request.urlretrieve("https://codeload.github.com/ggml-org/llama.cpp/zip/" + COMMIT, archive)
        if hashlib.file_digest(archive.open("rb"), "sha256").hexdigest() != SHA256:
            raise SystemExit("Native archive SHA-256 mismatch")
        prefix = "llama.cpp-" + COMMIT + "/"
        stage = Path(temp) / "source"; stage.mkdir()
        with zipfile.ZipFile(archive) as z:
            for item in z.infolist():
                if not item.filename.startswith(prefix):
                    raise ValueError("Unexpected native archive root")
                relative = item.filename[len(prefix):]
                if not relative: continue
                target = (stage / relative).resolve()
                if stage.resolve() not in target.parents: raise ValueError("Unsafe archive path")
                if item.is_dir(): target.mkdir(parents=True, exist_ok=True)
                else:
                    target.parent.mkdir(parents=True, exist_ok=True)
                    with z.open(item) as src, target.open("wb") as dst: shutil.copyfileobj(src, dst)
        (stage / ".ophelia-commit").write_text(COMMIT + "\n")
        stage.rename(DEST)
    print("Native source verified:", COMMIT)
if __name__ == "__main__": main()
