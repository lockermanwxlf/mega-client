package dev.megaclient.debug

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import dev.megaclient.MegaClientApp
import mega.privacy.android.data.filewrapper.FileWrapper
import java.io.File
import kotlin.concurrent.thread

/**
 * Debug builds only. Replays, against a picked SAF folder and a plain cache folder, the calls the
 * SDK's native layer makes on [FileWrapper] during a download, and has the SDK itself read a file
 * through it. Start with: adb shell am start -n dev.megaclient/.debug.SelfTestActivity
 */
class SelfTestActivity : Activity() {
    private lateinit var out: TextView
    private val log = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        out = TextView(this).apply { setPadding(24, 48, 24, 24); textSize = 12f }
        setContentView(ScrollView(this).apply { addView(out) })
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK)
    }

    @Deprecated("Simple debug screen")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val tree = data?.data
        thread {
            runCase("plain path") { File(cacheDir, "selftest").apply { deleteRecursively(); mkdirs() }.path }
            if (tree != null) {
                contentResolver.takePersistableUriPermission(
                    tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                runCase("SAF tree") { tree.toString() }
            } else {
                say("No folder picked; SAF case skipped")
            }
            say("DONE")
        }
    }

    private fun runCase(label: String, root: () -> String) {
        say("== $label ==")
        try {
            val top = FileWrapper.getFromUri(root()) ?: error("root not found")
            check(top.isFolder()) { "root is not a folder" }
            say("root name=${top.getName()} path=${top.getPath()} isPath=${FileWrapper.isPath(top.getUri())}")

            val dirUri = top.createNestedPath(listOf("mc-selftest"), true, true) ?: error("mkdir failed")
            val dir = FileWrapper.getFromUri(dirUri) ?: error("dir not found")
            check(dir.isFolder())
            check(top.createNestedPath(listOf("mc-selftest"), false, true) == dirUri) { "lookup differs" }

            val a = writeViaTemp(dir, "clip.mp4", "first", overwrite = false) ?: error("rename failed")
            check(dir.getChildByName("clip.mp4") != null) { "renamed file missing" }
            check(dir.getChildrenWithMetadata()!!.none { it.name.startsWith(".getxfer") }) { "temp file left" }
            say("written ${a.getName()} (${a.length()} B) uri=${a.getUri()}")

            check(writeViaTemp(dir, "clip.mp4", "second!", overwrite = false) == null) { "overwrite without flag" }
            val b = writeViaTemp(dir, "clip.mp4", "third!!!", overwrite = true) ?: error("overwrite failed")
            check(read(b) == "third!!!") { "overwrite content wrong: ${read(b)}" }
            val kids = dir.getChildrenWithMetadata()!!
            say("children: " + kids.joinToString { "${it.name}:${it.size}:${if (it.isFolder) "d" else "f"}:${it.path}" })
            check(kids.count { it.name == "clip.mp4" } == 1) { "duplicate names" }
            kids.filter { it.name.startsWith(".getxfer") }.forEach { FileWrapper.getFromUri(it.uri)?.deleteFile() }

            check(b.getParentFile()?.getUri() == dir.getUri()) { "parent ${b.getParentFile()?.getUri()} != ${dir.getUri()}" }

            // The SDK reads the file through FileWrapper over JNI.
            val api = (application as MegaClientApp).graph.sdk.api
            val fingerprint = api.getFingerprint(b.getUri())
            say("SDK fingerprint: $fingerprint")
            check(!fingerprint.isNullOrEmpty()) { "SDK could not read the file" }

            val sub = FileWrapper.getFromUri(dir.createNestedPath(listOf("sub"), true, true)!!)!!
            val moved = b.moveDocument(dir.getUri(), sub.getUri()) ?: error("move failed")
            check(sub.getChildByName("clip.mp4") != null && dir.getChildByName("clip.mp4") == null) { "move wrong" }
            check(!dir.deleteFolderIfEmpty()) { "deleted a non-empty folder" }
            check(moved.deleteFile()) { "delete failed" }
            check(sub.deleteFolderIfEmpty() && dir.deleteFolderIfEmpty()) { "cleanup failed" }
            check(top.getChildByName("mc-selftest") == null) { "folder still there" }
            say("PASS $label")
        } catch (e: Throwable) {
            Log.e(TAG, "FAIL $label", e)
            say("FAIL $label: $e")
        }
    }

    /** What the SDK does for a download: a temp file in the folder, written, then renamed. */
    private fun writeViaTemp(dir: FileWrapper, name: String, text: String, overwrite: Boolean): FileWrapper? {
        val tmpUri = dir.createNestedPath(listOf(".getxfer.${System.nanoTime()}.1.mega"), true, false) ?: error("temp create failed")
        val tmp = FileWrapper.getFromUri(tmpUri) ?: error("temp missing")
        val fd = tmp.getFileDescriptor(true) ?: -1
        check(fd >= 0) { "no write descriptor ($fd)" }
        ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.adoptFd(fd)).use { it.write(text.toByteArray()) }
        return tmp.renameOverwrite(dir.getUri(), name, overwrite)
    }

    private fun read(file: FileWrapper): String {
        val fd = file.getFileDescriptor(false) ?: -1
        check(fd >= 0) { "no read descriptor ($fd)" }
        return ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.adoptFd(fd)).use { it.readBytes().decodeToString() }
    }

    private fun say(line: String) {
        Log.i(TAG, line)
        runOnUiThread {
            log.appendLine(line)
            out.text = log
        }
    }

    private companion object {
        const val TAG = "SelfTest"
        const val PICK = 1
    }
}
