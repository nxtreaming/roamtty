package io.itermux.app.ui

import io.itermux.app.session.DownloadItem
import io.itermux.app.session.DownloadPhase
import io.itermux.app.session.ImageInsert
import io.itermux.app.session.ImageOutcome
import io.itermux.app.session.TransferStatus
import io.itermux.ssh.RemoteEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadTargetPathTest {
    @Test fun bareNamesLandInTheChosenDirectory() {
        assertEquals("/srv/app/report.pdf", uploadTargetPath("/srv/app", "report.pdf"))
        assertEquals("/report.pdf", uploadTargetPath("/", " report.pdf "))
        assertEquals("report.pdf", uploadTargetPath("", "report.pdf"))
        assertEquals("/srv/app/sub/report.pdf", uploadTargetPath("/srv/app", "sub/report.pdf"))
    }

    @Test fun typedPathsAreUsedAsIs() {
        assertEquals("/tmp/x.bin", uploadTargetPath("/srv/app", "/tmp/x.bin"))
        assertEquals("notes/x.bin", uploadTargetPath("/srv/app", "~/notes/x.bin"))
        assertEquals("", uploadTargetPath("/srv/app", "   "))
    }

    @Test fun localNamesNeverSelectAnotherDirectory() {
        assertEquals("a_b_c.txt", safeUploadName("a/b\\c.txt"))
    }

    @Test fun folderLabelsStayShortForButtons() {
        assertEquals("roamtty/", uploadFolderLabel("/home/dev/work/roamtty"))
        assertEquals("roamtty/", uploadFolderLabel("/home/dev/work/roamtty/"))
        assertEquals("upload/", uploadFolderLabel("e2e/upload"))
        assertEquals("/", uploadFolderLabel("/"))
        assertEquals("", uploadFolderLabel("   "))
    }

    @Test fun nameConflictMatchesEntriesInCurrentFolderOnly() {
        val entries = listOf(
            RemoteEntry("report.pdf", isDirectory = false, size = 100),
            RemoteEntry(".env", isDirectory = false, size = 12),
            RemoteEntry("dist", isDirectory = true, size = 0),
        )
        assertTrue(hasUploadNameConflict(entries, "report.pdf"))
        assertTrue(hasUploadNameConflict(entries, " .env "))
        assertTrue(hasUploadNameConflict(entries, "dist"))
        assertFalse(hasUploadNameConflict(entries, "report-v2.pdf"))
        assertFalse(hasUploadNameConflict(entries, "sub/report.pdf"))
        assertFalse(hasUploadNameConflict(entries, "/tmp/report.pdf"))
        assertFalse(hasUploadNameConflict(entries, "~/report.pdf"))
        assertFalse(hasUploadNameConflict(entries, "   "))
    }

    @Test fun progressFractionReflectsSingleAndMultiFileTransfers() {
        assertNull(transferProgressFraction(TransferStatus(running = false, bytes = 50, total = 100)))
        assertNull(transferProgressFraction(TransferStatus(running = true, bytes = 50, total = -1)))
        assertEquals(0.5f, transferProgressFraction(TransferStatus(running = true, bytes = 512, total = 1024))!!, 0.001f)
        assertEquals(1f, transferProgressFraction(TransferStatus(running = true, bytes = 0, total = 0))!!, 0.001f)

        val multi = TransferStatus(
            running = true,
            bytes = 250,
            total = 500,
            downloads = listOf(
                DownloadItem("/a", total = 100, phase = DownloadPhase.COMPLETE),
                DownloadItem("/b", total = 500, phase = DownloadPhase.RUNNING),
                DownloadItem("/c", total = 100, phase = DownloadPhase.WAITING),
            ),
        )
        assertEquals(0.5f, transferProgressFraction(multi)!!, 0.001f)

        val attachInit = TransferStatus(running = true, bytes = 0, total = -1, imageTotal = 2)
        assertNull(transferProgressFraction(attachInit))

        val attachRunning = TransferStatus(
            running = true,
            bytes = 500,
            total = 1000,
            imageTotal = 2,
            images = listOf(ImageInsert("a.pdf", ImageOutcome.INSERTED, "/tmp/roamtty-file-1-a.pdf")),
        )
        assertEquals(0.75f, transferProgressFraction(attachRunning)!!, 0.001f)
    }

    @Test fun floatingDockHoldsThenFadesSmoothlyToZero() {
        assertEquals(1f, floatingDockAlpha(1f), 0.001f)
        assertEquals(1f, floatingDockAlpha(0.6f), 0.001f)
        assertEquals(0.5f, floatingDockAlpha(0.3f), 0.001f)
        assertTrue(floatingDockAlpha(0.45f) > floatingDockAlpha(0.3f))
        assertTrue(floatingDockAlpha(0.3f) > floatingDockAlpha(0.15f))
        assertEquals(0f, floatingDockAlpha(0f), 0.001f)
        assertEquals(0f, floatingDockAlpha(-0.1f), 0.001f)
    }

    @Test fun cancelledDownloadWithCleanupFailureStillOpensDetailsDialog() {
        val ordinaryCancel = TransferStatus(running = false, result = "传输已取消", succeeded = false, cancelled = true, cleanupFailed = false)
        assertFalse(transferNeedsDetailsDialog(ordinaryCancel))

        val cleanupWarning = TransferStatus(
            running = false,
            result = "下载未完成，无法删除本地半成品，请在保存位置手动删除。",
            succeeded = false,
            cancelled = true,
            cleanupFailed = true,
        )
        assertTrue(transferNeedsDetailsDialog(cleanupWarning))

        val normalFailure = TransferStatus(running = false, result = "传输失败", succeeded = false, cancelled = false)
        assertTrue(transferNeedsDetailsDialog(normalFailure))

        val normalSuccess = TransferStatus(running = false, result = "传输完成", succeeded = true, cancelled = false)
        assertFalse(transferNeedsDetailsDialog(normalSuccess))
    }
}
