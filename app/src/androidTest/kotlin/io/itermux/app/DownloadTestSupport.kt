package io.itermux.app

import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import java.util.UUID
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode

/** Download rows are newest first, so a fixture row can sit below the fold: wait until it scrolls into view. */
internal fun ComposeTestRule.waitForDownloadEntry(name: String, timeoutMillis: Long = 10_000) = waitUntil(timeoutMillis) {
    runCatching {
        onNodeWithTag("download-files-list").performScrollToNode(hasTestTag("download-entry-$name"))
    }.isSuccess
}

internal fun UiAutomation.pickerShell(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(executeShellCommand(command)).bufferedReader().use { it.readText() }

internal fun UiAutomation.documentPickerPackages(): Set<String> =
    listOf(Intent.ACTION_OPEN_DOCUMENT_TREE, "${Intent.ACTION_CREATE_DOCUMENT} -c ${Intent.CATEGORY_OPENABLE} -t */*").map { action ->
        val activity = pickerShell("cmd package resolve-activity --brief -a $action").trim().lineSequence().last()
        requireNotNull(ComponentName.unflattenFromString(activity)) { "No system picker for $action" }.packageName
    }.toSet()

/** Send one press per visible dialog action. A second press during a slow save can create an empty sibling. */
internal class DownloadPickerConfirmation(private val packages: Set<String>) {
    private val clicked = mutableSetOf<Triple<Int, String, String>>()

    fun confirm(root: AccessibilityNodeInfo?) {
        val owner = root?.packageName?.toString() ?: return
        if (owner !in packages && !owner.endsWith(".permissioncontroller")) return
        for (id in listOf("android:id/button1", "$owner:id/action_file_operate")) {
            for (node in root.findAccessibilityNodeInfosByViewId(id)) {
                val action = Triple(node.windowId, id, node.text.toString())
                if (node.isEnabled && node.isClickable && clicked.add(action)) {
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    return
                }
            }
        }
    }
}

/** Give the real picker an isolated directory and clean up only documents created there. */
internal class DownloadPickerFolder(private val automation: UiAutomation) : AutoCloseable {
    private val directory = "Documents/roamtty-qa-${UUID.randomUUID()}"
    val document = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$directory")
    init { automation.pickerShell("mkdir -p /sdcard/$directory") }
    override fun close() { automation.pickerShell("rm -rf /sdcard/$directory") }
}
