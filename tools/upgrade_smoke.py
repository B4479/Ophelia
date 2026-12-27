"""Run only on a disposable emulator. Uses synthetic UI data and real signed APKs."""
from pathlib import Path
import re
import tempfile
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

APP = "io.dsh.localkb"
MARKER = "OpheliaUpgradeQA"
DOCUMENT = "probe.txt"
KEY = "OPHELIA17"
RESULT = "OfflineReceipt8492"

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

def find(label, attempts=12):
    last = ""
    for _ in range(attempts):
        try:
            tree = ui()
            nodes = [n.attrib for n in tree.iter("node")]
            last = str([(x.get("text"),x.get("content-desc")) for x in nodes])[:1200]
            # Android 11 exposes a separate "Preview the file ..." button
            # before the filename. Opening that preview does not select the file.
            for field in ("text", "content-desc", "class"):
                for node in nodes:
                    if node.get(field)==label:
                        return node
            for field in ("text", "content-desc"):
                for node in nodes:
                    if label in node.get(field,"") and not node.get(field,"").startswith("Preview the file "):
                        return node
        except (ET.ParseError, subprocess.CalledProcessError):
            pass
        time.sleep(1)
    raise AssertionError(f"Missing {label!r} in {last}")

def tap(label):
    click(find(label))

def click(node):
    x1,y1,x2,y2=map(int,re.findall(r"-?\d+",node.get("bounds","")))
    shell("input","tap",str((x1+x2)//2),str((y1+y2)//2))
    time.sleep(0.6)

def import_document():
    with tempfile.TemporaryDirectory() as tmp:
        source = Path(tmp)/DOCUMENT
        source.write_text(f"{KEY} 的离线测试回执为 {RESULT}。",encoding="utf-8")
        dest = "/sdcard/Download/"+DOCUMENT
        adb("push",str(source),dest)
        shell("am","broadcast","-a","android.intent.action.MEDIA_SCANNER_SCAN_FILE","-d","file://"+dest)
    tap(MARKER)
    tap("导入文件")
    time.sleep(1)
    tree = ui()
    if not any(DOCUMENT in n.get("text","") for n in tree.iter("node")):
        # The document picker starts on Recents on some API levels.
        if not any(n.get("text")=="Downloads" for n in tree.iter("node")):
            menu=next((n for n in tree.iter("node")
                       if n.get("content-desc") in ("Show roots","Open navigation drawer","Navigate up")),None)
            click(menu if menu is not None else find("android.widget.ImageButton"))
        tap("Downloads")
    # Tap the text, not the preview affordance on the document icon.
    tap(DOCUMENT)
    time.sleep(1)
    tree = ui()
    if "导入预览" not in ET.tostring(tree,encoding="unicode"):
        for node in tree.iter("node"):
            if (node.get("text","").upper() in ("OPEN","SELECT","DONE")
                    or node.get("content-desc","").upper() in ("OPEN","SELECT","DONE")
                    or node.get("resource-id","").endswith(":id/action_menu_select")):
                click(node)
                break
    tap("开始导入")
    find("就绪",30)
    print("Imported offline fixture into v0.5.0",flush=True)

def main(previous,candidate=None,version=None):
    assert "1" in (shell("getprop","ro.kernel.qemu"),shell("getprop","ro.boot.qemu"))
    assert "package:"+APP not in shell("pm","list","packages",APP)
    assert "Success" in adb("install",previous)
    api=int(shell("getprop","ro.build.version.sdk"))
    if api>=30:
        shell("cmd","connectivity","airplane-mode","enable")
    else:
        shell("settings","put","global","airplane_mode_on","1")
        shell("am","broadcast","-a","android.intent.action.AIRPLANE_MODE","--ez","state","true")
    shell("svc","wifi","disable")
    shell("svc","data","disable")
    assert shell("settings","get","global","airplane_mode_on")=="1"
    launch()
    tap("新建知识库")
    tap("android.widget.EditText")
    shell("input","text",MARKER)
    tap("创建")
    find(MARKER)
    print("Created fixture in v0.5.0",flush=True)
    import_document()
    if candidate is None:
        return
    shell("am","force-stop",APP)
    assert "Success" in adb("install","-r",candidate)
    assert "versionName="+version in shell("dumpsys","package",APP)
    launch()
    find(MARKER)
    tap("搜原文")
    tree=ui()
    assert "开始使用 Ophelia" not in ET.tostring(tree,encoding="unicode")
    tap("android.widget.EditText")
    shell("input","text",KEY)
    tap("发送")
    find(RESULT,30)
    assert shell("settings","get","global","airplane_mode_on")=="1"
    assert shell("pidof",APP)
    assert "Process: "+APP+"," not in adb("logcat","-d","-b","crash")
    print("PASS signed in-place upgrade, fixture retained and exact offline text retrieved")

if __name__=="__main__":
    try:
        main(*sys.argv[1:])
    except Exception:
        print(adb("logcat","-d","-b","crash")[-3000:],flush=True)
        raise
