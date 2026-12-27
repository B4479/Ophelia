"""Packaging regressions independent of Gradle and private signing material."""
import io
from struct import pack_into
from unittest import TestCase
from zipfile import ZipFile

from tools.verify_apk import verify_release


class ReleaseBoundaryTest(TestCase):
    def package(self, abi="arm64-v8a", machine=183, missing="", extra=b""):
        data = io.BytesIO()
        with ZipFile(data, "w") as apk:
            header = bytearray(20)
            pack_into("<H", header, 18, machine)
            for lib in ("androidx.graphics.path", "llama_bridge", "mlkit_google_ocr_pipeline", "onnxruntime", "onnxruntime4j_jni"):
                if lib != missing:
                    apk.writestr(f"lib/{abi}/lib{lib}.so", header)
            apk.writestr("classes.dex", b"Lio/dsh/localkb/MainActivity; Lai/onnxruntime/OrtSession;")
            apk.writestr("classes2.dex", b"Lorg/bouncycastle/cms/ Lcom/tom_roush/pdfbox/pdmodel/PDDocument;")
            apk.writestr("classes3.dex", extra)
        return ZipFile(data)

    def test_runtime_markers_can_span_multiple_dex_files(self):
        with self.package() as apk:
            verify_release(apk, "arm64-v8a")
        with self.package(abi="x86_64", machine=62) as apk:
            verify_release(apk, "x86_64")

    def test_rejects_est_in_secondary_dex(self):
        with self.package(extra=b"Lorg/bouncycastle/est/jcajce/") as apk:
            with self.assertRaisesRegex(ValueError, "EST code"):
                verify_release(apk, "arm64-v8a")

    def test_incomplete_or_mislabeled_native_payload_is_rejected(self):
        for options in ({"missing": "androidx.graphics.path"}, {"missing": "llama_bridge"}, {"abi": "x86_64"}, {"machine": 62}):
            with self.subTest(options=options), self.package(**options) as apk:
                with self.assertRaises(ValueError):
                    verify_release(apk, "arm64-v8a")
