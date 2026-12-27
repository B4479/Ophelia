package io.dsh.localkb

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29,34])
class MediaStorageTest {
    private val context:Context get()=RuntimeEnvironment.getApplication()

    @Test fun optionalStorageCannotBorrowTheSafetyMarginOrOverflow() {
        val dir=context.filesDir
        StorageBudget.requireBytes(context,dir,1,0)
        for((bytes,reserve) in listOf(-1L to 1L,1L to -1L,Long.MAX_VALUE to 1L)) {
            assertThrows(IllegalArgumentException::class.java) {
                StorageBudget.requireBytes(context,dir,bytes,reserve)
            }
        }
        assertFalse(StorageBudget.canCache(dir,dir.usableSpace))
        assertFalse(StorageBudget.canCache(dir,Long.MAX_VALUE))
        assertFalse(StorageBudget.canCache(dir,-1))
    }

    @Test fun onlyInstalledPrivateVoicePacksCanBeDeleted() {
        val private=TtsVoices.voicesRoot(context)
        assertEquals(private,TtsVoices.roots(context).first())
        val shared=File(context.cacheDir,"shared-voices").apply { mkdirs() }
        val temporary=context.noBackupFilesDir
        val zipFile=File(context.cacheDir,"voice-fixture.zip")
        ZipOutputStream(zipFile.outputStream()).use { zip ->
            fun entry(name:String,bytes:ByteArray) {
                zip.putNextEntry(ZipEntry("pack/$name"))
                zip.write(bytes)
                zip.closeEntry()
            }
            entry("meta.properties",("name=local\nref_seq_len=1\nref_bert_dim=1024\n"+
                "ssl_len=1\nref_audio_len=1\n").toByteArray())
            for(name in listOf("t2s_encoder","t2s_first_stage_decoder","t2s_stage_decoder","vits"))
                entry("${name}_fp32.onnx",byteArrayOf(1))
            entry("ref/ref_seq.i64",ByteArray(8))
            entry("ref/ref_bert.f32",ByteArray(4096))
            entry("ref/ssl.f32",ByteArray(3072))
            entry("ref/ref_audio.f32",ByteArray(4))
        }
        val installed=TtsVoices.importZip(context,Uri.fromFile(zipFile)).getOrThrow()
        val old=File(shared,"legacy")
        installed.dir.copyRecursively(old)
        val voices=TtsVoices.list(listOf(private,shared))
        assertTrue(voices.single { it.id==installed.id }.owned)
        val external=voices.single { it.dir==old }
        assertFalse(external.owned)
        assertFalse(TtsVoices.delete(external,private))
        assertFalse(TtsVoices.delete(external.copy(owned=true),private))
        assertTrue(File(old,"meta.properties").isFile)
        assertTrue(TtsVoices.delete(installed,private))
        assertFalse(installed.dir.exists())
        assertTrue(old.exists())
        assertTrue(temporary.listFiles().orEmpty().none { it.name.startsWith("voice-import-") })
    }

    @Test fun canceledInvalidImportCleansTemporaryFiles() {
        val invalid=File(context.cacheDir,"empty-pack.zip")
        ZipOutputStream(invalid.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("empty.txt"))
            zip.closeEntry()
        }
        assertTrue(TtsVoices.importZip(context,Uri.fromFile(invalid)).isFailure)
        assertTrue(context.noBackupFilesDir.listFiles().orEmpty().none { it.name.startsWith("voice-import-") })
    }

    @Test fun androidPdfBoxStillExtractsRealPdfTextAfterProviderUpgrade() {
        // Minimal one-page PDF with standard Helvetica and a valid xref table.
        val content="BT /F1 12 Tf 30 730 Td (Offline knowledge receipt 8492) Tj ET\n"
        val objects=listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            "<< /Length ${content.length} >>\nstream\n${content}endstream"
        )
        val pdf=StringBuilder("%PDF-1.4\n")
        val offsets=objects.mapIndexed { i, obj ->
            val offset=pdf.length
            pdf.append("${i+1} 0 obj\n$obj\nendobj\n")
            offset
        }
        val xref=pdf.length
        pdf.append("xref\n0 6\n0000000000 65535 f \n")
        offsets.forEach { pdf.append(it.toString().padStart(10,'0')+" 00000 n \n") }
        pdf.append("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context)
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(pdf.toString().toByteArray()).use { doc ->
            assertEquals(1,doc.numberOfPages)
            assertEquals("Offline knowledge receipt 8492",com.tom_roush.pdfbox.text.PDFTextStripper().getText(doc).trim())
        }
    }
}
