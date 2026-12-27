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
