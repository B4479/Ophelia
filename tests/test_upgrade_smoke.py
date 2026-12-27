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
