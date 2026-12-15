package x.vladgba.files

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException

/** Blocking file operations. Call from a background thread. Each returns the number of top-level items that failed. */
object FileOps {
    private const val MAX_DEPTH = 64

    /** Content fingerprint: SHA-256 of a file, or of a folder's sorted (path, file hash) list. Null if unreadable. */
    fun fingerprint(f: File, depth: Int = 0): String? = try {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        fun feed(x: File, rel: String, d: Int): Boolean {
            if (Thread.currentThread().isInterrupted || d > MAX_DEPTH) return false
            if (ShizukuFiles.isDirectory(x)) {
                if (isLink(x)) return true
                val kids = (if (ShizukuFiles.useFor(x)) ShizukuFiles.list(x)?.map { it.file } else x.listFiles()?.toList())
                    ?: return false
                for (k in kids.sortedBy { it.name }) if (!feed(k, rel + "/" + k.name, d + 1)) return false
            } else {
                md.update((rel + "\u0000").toByteArray())
                val buf = ByteArray(64 * 1024)
                ShizukuFiles.input(x).use { i -> while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
            }
            return true
        }
        if (feed(f, "", depth)) md.digest().joinToString("") { "%02x".format(it) } else null
    } catch (e: Exception) { null }

    /** What to do when the target name is taken. REPLACE on a folder merges into it. */
    enum class Policy { BOTH, REPLACE, SKIP }

    /** True when [transfer] runs the plain local code path, the only one that honours a [Policy]. */
    fun isLocalTransfer(src: List<File>, destDir: File): Boolean =
        !(FtpFiles.isFtp(destDir) || src.any(FtpFiles::isFtp) ||
            (ShizukuFiles.useFor(destDir) && src.all(ShizukuFiles::useFor)))

    /** Items whose name already exists in [destDir] (excluding a move onto itself). */
    fun conflicts(src: List<File>, destDir: File, move: Boolean): List<File> {
        val destCanon = canon(destDir)
        return src.filter { f ->
            !(move && f.parentFile?.let(::canon) == destCanon) && existsNoFollow(File(destDir, f.name))
        }
    }

    fun transfer(src: List<File>, destDir: File, move: Boolean, policy: (File) -> Policy = { Policy.BOTH }): Int {
        if (FtpFiles.isFtp(destDir) || src.any(FtpFiles::isFtp)) {
            return FtpFiles.transfer(FilesApplication.appContext, src, destDir, move)
        }
        if (ShizukuFiles.useFor(destDir) && src.all(ShizukuFiles::useFor))
            return ShizukuFiles.transfer(src, destDir, move) ?: src.size
        var failed = 0
        val destCanon = canon(destDir)
        for (f in src) {
            if (OpProgress.cancelled) break // the notification's Cancel button; finished files stay, none is half written
            if (move && f.parentFile?.let(::canon) == destCanon) continue // cut + paste in place: nothing to do
            if (isInside(destDir, f)) { failed++; continue } // a folder into itself would recurse until MAX_DEPTH
            val p = if (existsNoFollow(File(destDir, f.name))) policy(f) else Policy.BOTH
            if (p == Policy.SKIP) continue
            var target = if (p == Policy.REPLACE) File(destDir, f.name) else unique(destDir, f.name)
            // Replacing an item with itself (copy into its own folder) would delete the only copy: keep both instead.
            if (p == Policy.REPLACE && canon(target) == canon(f)) target = unique(destDir, f.name)
            val ok = if (p == Policy.REPLACE && target.isDirectory && f.isDirectory) {
                copy(f, target, 0) && (!move || delete(f)) // merge: same-named files are overwritten
            } else if (p == Policy.REPLACE && existsNoFollow(target) && !(target.isFile && f.isFile && !isLink(target)) && !delete(target)) {
                false
            } else if (move) {
                f.renameTo(target) || (copy(f, target, 0) && delete(f))
            } else {
                copy(f, target, 0)
            }
            if (!ok) failed++
        }
        return failed
    }

    fun deleteAll(files: List<File>): Int {
        var failed = 0
        files.forEachIndexed { i, f ->
            if (OpProgress.cancelled) return@forEachIndexed
            OpProgress.report("${f.name} (${i + 1}/${files.size})", i * 100 / files.size)
            if (!delete(f)) failed++
        }
        return failed
    }

    /** Recursive delete that never follows symlinks into their targets. */
    fun delete(f: File): Boolean {
        if (FtpFiles.isFtp(f)) return FtpFiles.delete(FilesApplication.appContext, f)
        if (ShizukuFiles.useFor(f)) return ShizukuFiles.delete(f)
        if (f.isDirectory && !isLink(f)) f.listFiles()?.forEach { delete(it) }
        // Not !f.exists(): that follows a link, so a dangling symlink we failed to delete would count as gone.
        return f.delete() || !existsNoFollow(f)
    }

    private fun copy(src: File, dst: File, depth: Int): Boolean = try {
        if (!ShizukuFiles.useFor(src) && !ShizukuFiles.useFor(dst) && existsNoFollow(dst) && canon(src) == canon(dst)) {
            true // onto itself (a merge into its own folder, or a link to it): opening dst for writing would empty src
        } else if (ShizukuFiles.isDirectory(src)) {
            if (depth > MAX_DEPTH || !(ShizukuFiles.isDirectory(dst) || dst.mkdirs() ||
                    (ShizukuFiles.useFor(dst) && ShizukuFiles.mkdirs(dst)))) {
                false
            } else {
                var ok = true
                val children = if (ShizukuFiles.useFor(src)) ShizukuFiles.list(src)?.map { it.file }
                    else src.listFiles()?.toList()
                children?.forEach { if (!OpProgress.cancelled && !copy(it, File(dst, it.name), depth + 1)) ok = false }
                    ?: run { ok = false }
                ok
            }
        } else if (ShizukuFiles.useFor(dst)) {
            ShizukuFiles.input(src).use { input ->
                val fd = ShizukuFiles.open(dst, ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
                    ?: throw IOException("Cannot write file")
                ParcelFileDescriptor.AutoCloseOutputStream(fd).use { input.copyTo(it, 64 * 1024) }
            }
            true
        } else {
            // Copy into a temp file and rename: a failed copy never leaves a 0-byte or half-written file,
            // and an existing file being replaced stays intact until the new one is complete.
            val tmp = File(dst.parentFile, ".${dst.name}.pfiles~")
            try {
                ShizukuFiles.input(src).use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
                tmp.setLastModified(src.lastModified())
                if (!tmp.renameTo(dst)) throw IOException("rename failed")
            } catch (e: IOException) {
                tmp.delete()
                throw e
            } catch (e: SecurityException) {
                tmp.delete()
                throw e
            }
            true
        }
    } catch (e: IOException) {
        false
    } catch (e: SecurityException) {
        false
    }

    /** "name.ext" -> "name (1).ext" until it doesn't collide. */
    fun unique(dir: File, name: String): File {
        var f = File(dir, name)
        // existsNoFollow: a dangling symlink is taken, or writing to it would create its target elsewhere.
        if (!existsNoFollow(f)) return f
        val dot = name.lastIndexOf('.')
        val isFileWithExt = dot > 0 && !ShizukuFiles.isDirectory(File(dir, name))
        val base = if (isFileWithExt) name.substring(0, dot) else name
        val ext = if (isFileWithExt) name.substring(dot) else ""
        var n = 1
        while (existsNoFollow(f)) f = File(dir, "$base (${n++})$ext")
        return f
    }

    private fun canon(f: File): String = try { f.canonicalPath } catch (e: IOException) { f.absolutePath }

    /** Same folder once symlinks are resolved (/sdcard and /storage/emulated/0 are one place). */
    fun sameDir(a: File, b: File): Boolean = canon(a) == canon(b)

    enum class DropCheck { OK, NOTHING_TO_DO, INTO_ITSELF }

    /** Whether dropping [files] into [dest] makes sense: not back into their own folder, not a folder into itself. */
    fun checkDrop(files: List<File>, dest: File): DropCheck = when {
        files.isEmpty() || files.all { f -> f.parentFile?.let { sameDir(it, dest) } == true } -> DropCheck.NOTHING_TO_DO
        files.any { isInside(dest, it) } -> DropCheck.INTO_ITSELF
        else -> DropCheck.OK
    }

    /** True if [dir] is [f] itself or lies inside it, resolving symlinks (/sdcard vs /storage/emulated/0). */
    fun isInside(dir: File, f: File): Boolean {
        if (!ShizukuFiles.isDirectory(f)) return false
        return (canon(dir) + File.separator).startsWith(canon(f) + File.separator)
    }

    /** lstat-based, so it also sees symlinks whose target is missing (File.exists() follows the link). */
    fun isLink(f: File): Boolean {
        if (ShizukuFiles.useFor(f)) return ShizukuFiles.isLink(f)
        return try { OsConstants.S_ISLNK(Os.lstat(f.path).st_mode) }
            catch (e: ErrnoException) { false }
    }

    /** Whether anything, a dangling symlink included, is at this path. */
    fun existsNoFollow(f: File): Boolean {
        if (ShizukuFiles.useFor(f)) return ShizukuFiles.exists(f)
        return try { Os.lstat(f.path); true }
            catch (e: ErrnoException) { false }
    }

    /** (file count, total bytes), not following symlinked folders. */
    fun stats(f: File, depth: Int = 0): LongArray {
        if (FtpFiles.isFtp(f)) return FtpFiles.stats(FilesApplication.appContext, f)
        if (depth == 0 && ShizukuFiles.useFor(f)) return ShizukuFiles.stats(f) ?: longArrayOf(0, 0)
        if (!f.isDirectory) return longArrayOf(1, f.length())
        val out = longArrayOf(0, 0)
        if (depth > MAX_DEPTH || (depth > 0 && isLink(f))) return out
        f.listFiles()?.forEach {
            val s = stats(it, depth + 1)
            out[0] += s[0]; out[1] += s[1]
        }
        return out
    }

    /**
     * Write via a temp file + rename so a crash never leaves a half-written file; falls back to a direct write.
     * A symlink is resolved first so the link itself survives, and the executable bit is carried over.
     */
    fun writeAtomic(file: File, bytes: ByteArray): Boolean {
        if (ShizukuFiles.useFor(file)) return ShizukuFiles.writeAtomic(file, bytes)
        return try {
        val f = try { file.canonicalFile } catch (e: IOException) { file }
        val tmp = File(f.parentFile, "." + f.name + ".pfiles~")
        try {
            java.io.FileOutputStream(tmp).use { it.write(bytes); it.flush(); it.fd.sync() }
        } catch (e: IOException) {
            // Disk full or unwritable folder: do not fall back to writing over the original, that would empty it.
            tmp.delete()
            throw e
        }
        if (f.canExecute()) tmp.setExecutable(true, false)
        if (!tmp.renameTo(f)) {
            tmp.delete()
            f.writeBytes(bytes) // folder is not writable for new files (rename needs it), but the file itself may be
        }
        true
        } catch (e: Exception) { false }
    }

    fun validName(n: String) = n.isNotEmpty() && '/' !in n && '\u0000' !in n && n != "." && n != ".."
}
