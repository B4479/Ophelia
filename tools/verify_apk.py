#!/usr/bin/env python3
"""Check all packaged arm64 ELF LOAD alignments and uncompressed ZIP offsets."""
import json
import struct
import sys
import zipfile
from pathlib import Path

def check(path):
    results = []
    with zipfile.ZipFile(path) as apk, open(path, "rb") as raw:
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
    print(json.dumps(check(Path(sys.argv[1])),ensure_ascii=False,indent=2))
