"""Exercise both representations used by UIAutomator without requiring adb."""
from unittest import TestCase
from unittest.mock import patch
from xml.etree.ElementTree import fromstring

from tools import upgrade_smoke as smoke


class PickerTest(TestCase):
    def test_handles_dictionary_and_xml_controls(self):
        node = fromstring('<node content-desc="Show roots" bounds="[10,20][50,80]"/>')
        with patch.object(smoke, "shell") as shell, patch.object(smoke.time, "sleep"):
            for item in (node, node.attrib):
                smoke.click(item)
                shell.assert_called_once_with("input", "tap", "30", "50")
                shell.reset_mock()

    def test_file_selection_prefers_filename_over_preview(self):
        tree = fromstring('<hierarchy><node content-desc="Preview the file probe.txt"/>'
                          '<node text="probe.txt" bounds="[14,21][16,25]"/></hierarchy>')
        with patch.object(smoke, "ui", return_value=tree):
            self.assertEqual(smoke.find("probe.txt", 1)["bounds"], "[14,21][16,25]")

    def test_long_press_selects_a_file_in_multiple_selection_mode(self):
        with patch.object(smoke, "shell") as shell, patch.object(smoke.time, "sleep"):
            smoke.click({"bounds":"[14,21][16,25]"}, hold=True)
            shell.assert_called_once_with("input", "swipe", "15", "23", "15", "23", "850")


class OfflineUpgradeTest(TestCase):
    def run_install(self, fresh):
        calls = []
        def fake_shell(*args):
            return {
                ("getprop", "ro.kernel.qemu"): "1",
                ("getprop", "ro.build.version.sdk"): "29" if fresh else "35",
                ("settings", "get", "global", "airplane_mode_on"): "1",
                ("dumpsys", "package", smoke.APP): "versionName=0.5.2",
                ("pidof", smoke.APP): "42",
            }.get(args, "")

        def fake_adb(*args):
            calls.append(args)
            return "Success" if args[0] == "install" else ""

        with (patch("builtins.print"),
              patch.object(smoke.time, "sleep"),
              patch.object(smoke, "adb", fake_adb),
              patch.object(smoke, "shell", fake_shell),
              patch.object(smoke, "launch"),
              patch.object(smoke, "import_document"),
              patch.object(smoke, "ui", return_value=fromstring("<hierarchy/>")),
              patch.object(smoke, "tap"),
              patch.object(smoke, "find") as find):
            smoke.main("-" if fresh else "previous.apk", "candidate.apk", "0.5.2")
            find.assert_any_call("同义词 · 中央处理器")
            find.assert_any_call(" · 原词", 30)
            find.assert_any_call(smoke.RESULT, 30)
            find.assert_any_call("已完成 1 / 1 份语义文档", 3)
            if fresh:
                find.assert_any_call("已关闭 · 加速数据")
        return [call for call in calls if call[0] == "install"]

    def test_arm_upgrade_installs_previous_then_replaces(self):
        self.assertEqual(self.run_install(False), [
            ("install", "previous.apk"), ("install", "-r", "candidate.apk")
        ])

    def test_x86_fresh_install_does_not_require_previous(self):
        self.assertEqual(self.run_install(True), [("install", "candidate.apk")])
