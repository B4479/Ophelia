#!/usr/bin/env python3
"""Check all packaged 64-bit ELF LOAD alignments and uncompressed ZIP offsets."""
import json
import struct
import sys
import zipfile
from pathlib import Path

def verify_release(apk, abi):
    """Check distribution APKs after R8 and ABI splitting, before and after signing."""
    required = {"libandroidx.graphics.path.so", "libllama_bridge.so", "libmlkit_google_ocr_pipeline.so",
                "libonnxruntime.so", "libonnxruntime4j_jni.so"}
    native = {n for n in apk.namelist() if n.endswith(".so")}
    if native != {"lib/"+abi+"/"+name for name in required}:
        raise ValueError(f"Unexpected native payload for {abi}: {sorted(native)}")
    machine = {"arm64-v8a": 183, "x86_64": 62}[abi]
    for name in native:
        with apk.open(name) as stream:
            if struct.unpack_from("<H", stream.read(20), 18)[0] != machine:
                raise ValueError("Incorrect ELF machine: "+name)
    # Check the code actually delivered. The PDF library's unused EST client
    # contains a permissive trust manager that must not enter either APK.
    missing = {b"Lorg/bouncycastle/cms/", b"Lcom/tom_roush/pdfbox/pdmodel/PDDocument;",
               b"Lai/onnxruntime/OrtSession;", b"Lio/dsh/localkb/MainActivity;"}
    for name in apk.namelist():
        if name.startswith("classes") and name.endswith(".dex"):
            data = apk.read(name)
            if b"Lorg/bouncycastle/est/" in data:
                raise ValueError("Unexpected EST code in "+name)
            missing = {marker for marker in missing if marker not in data}
    if missing:
        raise ValueError(f"Missing runtime classes: {sorted(missing)}")

def check(path, abi=None):
    results = []
    with zipfile.ZipFile(path) as apk, open(path, "rb") as raw:
        if abi is not None:
            verify_release(apk, abi)
        for entry in apk.infolist():
            if not entry.filename.endswith(".so"): continue
            data = apk.read(entry)
            if data[:6] != b"\x7fELF\x02\x01": raise ValueError("Expected ELF64 little endian: "+entry.filename)
            offset = struct.unpack_from("<Q",data,32)[0]
            size,count = struct.unpack_from("<HH",data,54)
            alignments = [struct.unpack_from("<Q",data,offset+i*size+48)[0] for i in range(count)
                          if struct.unpack_from("<I",data,offset+i*size)[0] == 1]
            if not alignments or min(alignments) < 16384:
                raise ValueError("ELF LOAD alignment below 16 KiB: "+entry.filename+" "+str(alignments))
            raw.seek(entry.header_offset+26)
            names,extras=struct.unpack("<HH",raw.read(4))
            data_offset=entry.header_offset+30+names+extras
            if entry.compress_type == zipfile.ZIP_STORED and data_offset % 16384:
                raise ValueError("Uncompressed native ZIP entry not aligned: "+entry.filename)
            results.append({"file":entry.filename,"load_alignment":min(alignments),"compressed":entry.compress_type!=0})
    if not results: raise ValueError("APK has no native libraries")
    return results
if __name__ == "__main__":
    print(json.dumps(check(Path(sys.argv[1]), *sys.argv[2:]),ensure_ascii=False,indent=2))
