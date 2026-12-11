import contextlib
import importlib.util
import io
import pathlib
import sys
import tempfile
import unittest
import zipfile
from unittest import mock

TOOLS = pathlib.Path(__file__).resolve().parents[1] / "tools"
def module(name):
    spec = importlib.util.spec_from_file_location(name, TOOLS / (name + ".py"))
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result

quantize, pack, verify, align = map(module, ["quantize", "pack_zip", "verify_pack", "align16k"])

class ToolsRegression(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="ophelia-test-")
        self.root = pathlib.Path(self.temp.name)
        self.source = self.root / "source"
        self.source.mkdir()
        (self.source / "meta.properties").write_text("type=v2\nref_seq_len=1\nref_bert_dim=1024\nssl_len=1\nref_audio_len=1\n", encoding="utf8")
        for name in verify.REQUIRED_ONNX:
            (self.source / name).write_bytes(b"invalid-onnx-fixture")
        for name, size in {"ref_seq.i64": 8, "ref_bert.f32":4096, "ssl.f32":3072,"ref_audio.f32":4}.items():
            (self.source / "ref").mkdir(exist_ok=True)
            (self.source / "ref" / name).write_bytes(bytes(size))
    def tearDown(self):
        self.temp.cleanup()
    def test_quantization_rejects_overlapping_and_existing_paths(self):
        for target in [self.source, self.source / "child", self.root]:
            with self.assertRaises(ValueError):
                quantize.validate_paths(str(self.source), str(target))
        target = self.root / "existing"; target.mkdir()
        (target / "sentinel").write_text("keep")
        with self.assertRaises(FileExistsError):
            quantize.quantize(str(self.source), str(target))
        self.assertEqual("keep", (target / "sentinel").read_text())
    def test_failed_quantization_preserves_source_and_no_partial_output(self):
        target = self.root / "output"
        with mock.patch.object(quantize, "_quantize_copy", side_effect=RuntimeError("fixture failure")):
            with self.assertRaises(RuntimeError):
                quantize.quantize(str(self.source),str(target))
        self.assertTrue((self.source / "meta.properties").exists())
        self.assertFalse(target.exists())
        self.assertFalse(list(self.root.glob(".quantize-*")))
    def test_successful_quantization_publishes_complete_new_directory(self):
        target = self.root / "output"
        with mock.patch.object(quantize, "_quantize_copy"):
            quantize.quantize(str(self.source),str(target))
        self.assertTrue((target / "meta.properties").exists())
    def test_pack_rejects_output_inside_source(self):
        with self.assertRaises(ValueError):
            pack.pack(str(self.source),str(self.source / "recursive.zip"))
        self.assertFalse((self.source / "recursive.zip").exists())
    def test_zip_and_directory_share_dimension_checks(self):
        self.assertEqual([],verify.check_dir(str(self.source),False))
        (self.source/"ref/ref_seq.i64").write_bytes(b"x")
        output = self.root / "voice.zip"
        pack.pack(str(self.source),str(output))
        self.assertTrue(any("ref_seq.i64" in s for s in verify.check_zip(str(output),False)))
    def test_zip_honors_onnx_validation(self):
        output = self.root/"voice.zip"; pack.pack(str(self.source),str(output))
        with mock.patch.dict(sys.modules, {"onnxruntime":None}):
            self.assertTrue(any("onnxruntime" in s for s in verify.check_zip(str(output),True)))
        self.assertEqual([],verify.check_zip(str(output),False))
    def test_zip_rejects_traversal_and_duplicate_paths(self):
        for names in [["../escape"], ["x","x"], ["folder/../x","x"]]:
            output=self.root/"bad.zip"
            with zipfile.ZipFile(output,"w") as z:
                for name in names: z.writestr(name,"fixture")
            self.assertTrue(verify.check_zip(str(output),False))
        self.assertFalse((self.root/"escape").exists())
    def test_signing_passwords_not_logged(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), mock.patch.object(align.subprocess,"run", return_value=mock.Mock(returncode=0)):
            align.run(["apksigner","--ks-pass","pass:secret-one","--key-pass","pass:secret-two"])
        self.assertNotIn("secret-one",out.getvalue())
        self.assertNotIn("secret-two",out.getvalue())

if __name__ == "__main__":
    unittest.main()
