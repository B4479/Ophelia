"""Run only on a disposable emulator. Uses synthetic UI data and real signed APKs."""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

APP = "io.dsh.localkb"
MARKER = "OpheliaUpgradeQA"

def adb(*args):
    return subprocess.check_output(["adb", *args], timeout=120).decode("utf-8", "replace").strip()

def shell(*args):
    return adb("shell", *args)

def launch():
    report = shell("am", "start", "-W", "-n", APP+"/.MainActivity")
    if "Status: ok" not in report:
        raise RuntimeError(report)
    time.sleep(2)

def ui():
    shell("uiautomator", "dump", "/sdcard/test-ui.xml")
    return ET.fromstring(adb("exec-out","cat","/sdcard/test-ui.xml"))

def find(label):
    last = ""
    for _ in range(12):
        try:
            tree = ui()
            nodes = [n.attrib for n in tree.iter("node")]
            last = str([(x.get("text"),x.get("content-desc")) for x in nodes])[:1200]
            for node in nodes:
                if any(label in node.get(k,"") for k in ("text","content-desc","class")):
                    return node
        except (ET.ParseError, subprocess.CalledProcessError):
            pass
        time.sleep(1)
    raise AssertionError(f"Missing {label!r} in {last}")

def tap(label):
    x1,y1,x2,y2=map(int,re.findall(r"\d+",find(label)["bounds"]))
    shell("input","tap",str((x1+x2)//2),str((y1+y2)//2))
    time.sleep(0.6)

def main(previous,candidate,version):
    assert shell("getprop","ro.kernel.qemu")=="1"
    assert not shell("pm","path",APP).startswith("package:")
    assert "Success" in adb("install",previous)
    shell("cmd","connectivity","airplane-mode","enable")
    launch()
    tap("新建知识库")
    tap("android.widget.EditText")
    shell("input","text",MARKER)
    tap("创建")
    find(MARKER)
    print("Created fixture in v0.5.0",flush=True)
    shell("am","force-stop",APP)
    assert "Success" in adb("install","-r",candidate)
    assert "versionName="+version in shell("dumpsys","package",APP)
    launch()
    find(MARKER)
    tap("搜原文")
    tree=ui()
    assert "开始使用 Ophelia" not in ET.tostring(tree,encoding="unicode")
    find("android.widget.EditText")
    assert shell("pidof",APP)
    assert "FATAL EXCEPTION" not in adb("logcat","-d","-b","crash")
    print("PASS signed in-place upgrade, fixture retained and offline search opens")

if __name__=="__main__":
    main(*sys.argv[1:])
