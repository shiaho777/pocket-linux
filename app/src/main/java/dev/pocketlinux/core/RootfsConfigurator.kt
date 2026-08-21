package dev.pocketlinux.core

import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

private const val TAG = "RootfsConfigurator"

class RootfsConfigurator {

    private data class WriteOp(
        val file: File,
        val content: String,
        val executable: Boolean = false
    )

    private val ops = mutableListOf<WriteOp>()

    fun write(file: File, content: String, executable: Boolean = false) {
        ops.add(WriteOp(file, content, executable))
    }

    fun write(rootfsDir: File, relativePath: String, content: String, executable: Boolean = false) {
        write(File(rootfsDir, relativePath), content, executable)
    }

    fun flush() {
        if (ops.isEmpty()) return

        val startTime = System.nanoTime()

        val dirsToCreate = LinkedHashSet<String>(ops.size)
        for (op in ops) {
            op.file.parentFile?.path?.let { dirsToCreate.add(it) }
        }
        for (dir in dirsToCreate) {
            File(dir).mkdirs()
        }

        val executableFiles = mutableListOf<File>()
        for (op in ops) {
            BufferedOutputStream(FileOutputStream(op.file), 65536).use { out ->
                out.write(op.content.toByteArray(Charsets.UTF_8))
            }
            if (op.executable) {
                executableFiles.add(op.file)
            }
        }

        for (file in executableFiles) {
            file.setExecutable(true, false)
        }

        val elapsed = (System.nanoTime() - startTime) / 1_000_000
        Log.d(TAG, "Flushed ${ops.size} files (${executableFiles.size} executable) " +
                "across ${dirsToCreate.size} dirs in ${elapsed}ms")

        ops.clear()
    }

    val size: Int get() = ops.size
}
