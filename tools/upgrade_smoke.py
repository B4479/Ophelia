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

def click(node, hold=False):
    x1,y1,x2,y2=map(int,re.findall(r"-?\d+",node.get("bounds","")))
    x,y=str((x1+x2)//2),str((y1+y2)//2)
    if hold:
        shell("input","swipe",x,y,x,y,"850")
    else:
        shell("input","tap",x,y)
    time.sleep(0.6)

def import_document():
    with tempfile.TemporaryDirectory() as tmp:
        source = Path(tmp)/DOCUMENT
        source.write_text(f"中央处理器的离线测试回执为 {RESULT}。查询编号为 {KEY}。",encoding="utf-8")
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
    # Android 11 opens Downloads in grid view. The list layout keeps
    # the selection target clear of the separate thumbnail preview.
    find(DOCUMENT)
    for attempt in range(8):
        tree = ui()
        nodes=list(tree.iter("node"))
        if any(n.get("text")=="开始导入" or n.get("package")==APP for n in nodes):
            break
        controls=[n for n in nodes if n.get("enabled")=="true"]
        def button(*labels):
            return next((n for n in controls if n.get("text","").upper() in labels
                         or n.get("content-desc","").upper() in labels),None)
        confirm=button("OPEN","SELECT","DONE","CHOOSE","OK")
        listing=button("LIST VIEW")
        title=button(DOCUMENT.upper())
        print("Picker",attempt,[(n.get("text"),n.get("content-desc"),n.get("bounds"))
              for n in nodes if n.get("text") or n.get("content-desc")],flush=True)
        if confirm is not None:
            click(confirm)
        elif listing is not None:
            click(listing)
        elif button("SELECT ALL") is not None:
            click(button("SELECT ALL"))
        elif title is not None:
            if attempt==4 and button("MORE OPTIONS") is not None:
                click(button("MORE OPTIONS"))
            else:
                click(title,hold=attempt in (2,3,6))
        elif button("SHOW ROOTS") is None:
            shell("input","keyevent","BACK")
        time.sleep(0.75)
    tap("开始导入")
    find("就绪",30)
    print("Imported offline fixture",flush=True)

def open_completed_index():
    # Verify the bundled ONNX model actually produced embeddings and that
    # background indexing finished after restart, even on an upgraded database.
    for attempt in range(6):
        tap("检索加速")
        try:
            find("已完成 1 / 1 份语义文档",3)
            break
        except AssertionError:
            if attempt == 5:
                raise
            tap("返回")
            time.sleep(2)

def main(previous,candidate=None,version=None):
    assert "1" in (shell("getprop","ro.kernel.qemu"),shell("getprop","ro.boot.qemu"))
    assert "package:"+APP not in shell("pm","list","packages",APP)
    fresh = previous == "-"
    if fresh and not candidate:
        raise ValueError("A fresh installation requires a candidate")
    assert "Success" in adb("install",candidate if fresh else previous)
    api=int(shell("getprop","ro.build.version.sdk"))
    if api>=30:
        shell("cmd","connectivity","airplane-mode","enable")
    else:
        shell("settings","put","global","airplane_mode_on","1")
    shell("svc","wifi","disable")
    shell("svc","data","disable")
    assert shell("settings","get","global","airplane_mode_on")=="1"
    launch()
    tap("新建知识库")
    tap("android.widget.EditText")
    shell("input","text",MARKER)
    tap("创建")
    find(MARKER)
    print("Created fixture library",flush=True)
    import_document()
    if candidate is None:
        return
    shell("am","force-stop",APP)
    if not fresh:
        assert "Success" in adb("install","-r",candidate)
    assert "versionName="+version in shell("dumpsys","package",APP)
    launch()
    tap(MARKER)
    open_completed_index()
    if fresh:
        tap("关闭并清理")
        find("已关闭加速")
        tap("检索加速")
        find("已关闭 · 加速数据")
        tap("开启加速")
        time.sleep(3)
        open_completed_index()
    tap("返回")
    tap("同义词")
    find("使用内置同义词")
    tap("取消")
    tap("搜原文")
    tree=ui()
    assert "开始使用 Ophelia" not in ET.tostring(tree,encoding="unicode")
    # "cpu" is absent from the imported file. Require both the original
    # receipt and the synonym evidence label before testing the literal ID.
    tap("android.widget.EditText")
    shell("input","text","cpu")
    tap("发送")
    find(RESULT,30)
    find("同义词 · 中央处理器")
    tap("android.widget.EditText")
    shell("input","text",KEY)
    tap("发送")
    find(" · 原词",30)
    assert shell("settings","get","global","airplane_mode_on")=="1"
    assert shell("pidof",APP)
    assert "Process: "+APP+"," not in adb("logcat","-d","-b","crash")
    mode = "fresh install and restart" if fresh else "signed in-place upgrade"
    print(f"PASS {mode}, persisted offline document, index ready, alias and literal retrieval")

if __name__=="__main__":
    try:
        main(*sys.argv[1:])
    except Exception:
        print(adb("logcat","-d","-b","crash")[-3000:],flush=True)
        raise
