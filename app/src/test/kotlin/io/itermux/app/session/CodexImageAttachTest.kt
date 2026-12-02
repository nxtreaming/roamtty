package io.itermux.app.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class CodexImageAttachTest {
    @Test fun successiveImagesRemainSeparateWithoutSubmittingThePrompt() {
        val paths = List(3) { CodexImageAttach.newRemotePngPath() }
        val input = "compare" + paths.joinToString("") { CodexImageAttach.pathForPaste(it) } + "please"
        assertEquals(listOf("compare") + paths + "please", input.split(Regex("\\s+")))
        assertFalse(input.contains('\r') || input.contains('\n'))
    }
    @Test fun remotePathIsUniquePngUnderTmp() {
        val a = CodexImageAttach.newRemotePngPath()
        val b = CodexImageAttach.newRemotePngPath()
        assertTrue(a.startsWith("/tmp/roamtty-img-") && a.endsWith(".png"))
        assertTrue(b.startsWith("/tmp/roamtty-img-") && b.endsWith(".png"))
        assertTrue(a != b)
    }

    @Test fun attachmentPathPreservesExtensionAndStaysShellSafe() {
        val pdf = CodexImageAttach.newRemoteAttachmentPath("Q4 Design Spec (v2).pdf")
        assertTrue(pdf.startsWith("/tmp/roamtty-file-") && pdf.endsWith("-Q4_Design_Spec_v2.pdf"))
        assertFalse(pdf.any { it.isWhitespace() || it in "'\"()$&;|" })

        val cjk = CodexImageAttach.newRemoteAttachmentPath("产品方案 最终版.docx")
        assertTrue(cjk.startsWith("/tmp/roamtty-file-") && cjk.endsWith("-file.docx"))

        val noExt = CodexImageAttach.newRemoteAttachmentPath("Dockerfile")
        assertTrue(noExt.startsWith("/tmp/roamtty-file-") && noExt.endsWith("-Dockerfile"))

        val strippedDir = CodexImageAttach.newRemoteAttachmentPath("../../etc/crash.log")
        assertTrue(strippedDir.startsWith("/tmp/roamtty-file-") && strippedDir.endsWith("-crash.log"))
        assertFalse(strippedDir.contains(".."))

        val doubleDots = CodexImageAttach.newRemoteAttachmentPath("report..final.pdf")
        assertTrue(doubleDots.startsWith("/tmp/roamtty-file-") && doubleDots.endsWith("-report.final.pdf"))
        assertFalse(doubleDots.contains(".."))

        val second = CodexImageAttach.newRemoteAttachmentPath("crash.log")
        assertTrue(strippedDir != second)
    }

    @Test fun rasterImagesAreSeparatedFromGeneralAttachments() {
        assertTrue(CodexImageAttach.isImageAttachment("image/png", "shot.png"))
        assertTrue(CodexImageAttach.isImageAttachment("image/jpeg", "IMG_001"))
        assertTrue(CodexImageAttach.isImageAttachment("image/heic", "photo.heic"))
        assertTrue(CodexImageAttach.isImageAttachment("application/octet-stream", "diagram.webp"))
        assertTrue(CodexImageAttach.isImageAttachment(null, "capture.JPG"))

        assertFalse(CodexImageAttach.isImageAttachment("image/svg+xml", "icon.svg"))
        assertFalse(CodexImageAttach.isImageAttachment("application/pdf", "spec.pdf"))
        assertFalse(CodexImageAttach.isImageAttachment("text/plain", "trace.log"))
        assertFalse(CodexImageAttach.isImageAttachment("application/zip", "logs.zip"))
        assertFalse(CodexImageAttach.isImageAttachment("audio/mpeg", "voice.mp3"))
        assertFalse(CodexImageAttach.isImageAttachment("video/mp4", "demo.mp4"))
        assertFalse(CodexImageAttach.isImageAttachment("application/octet-stream", "dump.bin"))
    }
}
