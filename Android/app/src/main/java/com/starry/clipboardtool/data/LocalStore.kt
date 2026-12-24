package com.starry.clipboardtool.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID

class LocalStore(context: Context) {
    private val imagesDir = File(context.filesDir, "images").apply { mkdirs() }
    private val filesDir = File(context.filesDir, "files").apply { mkdirs() }
    private val db: SQLiteDatabase =
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("clipboard.db"), null)

    init {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS entries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                type TEXT NOT NULL,
                content TEXT NOT NULL DEFAULT '',
                hash TEXT NOT NULL DEFAULT '',
                thumb BLOB NULL,
                source TEXT NOT NULL DEFAULT 'local',
                created_at INTEGER NOT NULL,
                file_size INTEGER NOT NULL DEFAULT 0,
                sync_state TEXT NOT NULL DEFAULT ''
            );
            """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_hash ON entries(hash)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_created_at ON entries(created_at DESC)")
        ensureColumn("file_size", "INTEGER NOT NULL DEFAULT 0")
        ensureColumn("sync_state", "TEXT NOT NULL DEFAULT ''")
    }

    private fun ensureColumn(name: String, definition: String) {
        var found = false
        db.rawQuery("PRAGMA table_info(entries)", null).use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name) {
                    found = true
                    break
                }
            }
        }
        if (!found) {
            db.execSQL("ALTER TABLE entries ADD COLUMN $name $definition")
        }
    }

    fun newImageFile(): File = File(imagesDir, "${UUID.randomUUID()}.png")

    fun newRemoteFile(name: String): File {
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        return File(filesDir, "${UUID.randomUUID()}_$safe")
    }

    fun saveImageFile(bytes: ByteArray): String =
        newImageFile().also { it.writeBytes(bytes) }.absolutePath

    fun saveImageFileFromStream(input: InputStream): File =
        newImageFile().also { f -> f.outputStream().use { input.copyTo(it) } }

    fun saveRemoteFile(name: String, bytes: ByteArray): String =
        newRemoteFile(name).also { it.writeBytes(bytes) }.absolutePath

    fun saveRemoteFileFromStream(name: String, input: InputStream): File =
        newRemoteFile(name).also { f -> f.outputStream().use { input.copyTo(it) } }

    /** 更新条目同步状态（"" | local_only_oversize | syncing | manual_synced）。 */
    fun updateSyncState(id: Long, state: String) {
        db.execSQL("UPDATE entries SET sync_state = ? WHERE id = ?", arrayOf(state, id))
    }

    /** 新增条目，按哈希去重（图片按原图字节、其余按 type\0content）；重复或失败返回 -1L，成功返回新 rowId。 */
    fun add(e: Entry): Long {
        val hash = hashOf(e)
        if (exists(hash)) {
            touch(hash)
            return -1L
        }
        val size = if (e.fileSize > 0) e.fileSize
            else if (e.type == "image" || e.type == "file") File(e.content).let { if (it.exists()) it.length() else 0L }
            else 0L
        val cv = ContentValues().apply {
            put("type", e.type)
            put("content", e.content)
            put("hash", hash)
            if (e.thumb != null) put("thumb", e.thumb) else putNull("thumb")
            put("source", e.source)
            put("created_at", e.createdAt)
            put("file_size", size)
            put("sync_state", e.syncState)
        }
        return db.insert("entries", null, cv)
    }

    /** 跨端同步用内容哈希（与服务器/Windows 算法一致：文本 type\0content、图片字节）。 */
    fun hashForSync(e: Entry): String = hashOf(e)

    /** 按内容哈希删除条目（同步删除用），并清理图片文件。 */
    fun deleteByHash(hash: String) {
        db.rawQuery("SELECT type, content FROM entries WHERE hash = ?", arrayOf(hash)).use { c ->
            while (c.moveToNext()) {
                val type = c.getString(0)
                val content = c.getString(1)
                if (type == "image" || type == "file") File(content).delete()
            }
        }
        db.execSQL("DELETE FROM entries WHERE hash = ?", arrayOf(hash))
    }

    private fun hashOf(e: Entry): String {
        val md = MessageDigest.getInstance("SHA-256")
        if (e.type == "image" || e.type == "file") {
            val f = File(e.content)
            if (f.exists()) {
                val buf = ByteArray(8192)
                DigestInputStream(FileInputStream(f), md).use { dis ->
                    while (dis.read(buf) != -1) { /* streaming hash */ }
                }
                return md.digest().joinToString("") { "%02x".format(it) }
            }
        }
        val bytes = "${e.type}\u0000${e.content}".toByteArray()
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun exists(hash: String): Boolean {
        db.rawQuery("SELECT COUNT(*) FROM entries WHERE hash = ?", arrayOf(hash)).use {
            return it.moveToFirst() && it.getLong(0) > 0
        }
    }

    private fun touch(hash: String) {
        db.execSQL("UPDATE entries SET created_at = ? WHERE hash = ?",
            arrayOf(System.currentTimeMillis() / 1000, hash))
    }

    fun query(search: String?, type: String?, source: String?): List<Entry> {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (!search.isNullOrBlank()) {
            where += "type != 'image' AND content LIKE ? ESCAPE '\\'"
            args += "%${search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")}%"
        }
        if (!type.isNullOrEmpty()) { where += "type = ?"; args += type }
        if (!source.isNullOrEmpty()) { where += "source = ?"; args += source }
        val sql = "SELECT id, type, content, thumb, source, created_at, file_size, sync_state FROM entries" +
            (if (where.isEmpty()) "" else " WHERE ${where.joinToString(" AND ")}") +
            " ORDER BY created_at DESC"
        val list = mutableListOf<Entry>()
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                list += Entry(
                    id = c.getLong(0), type = c.getString(1), content = c.getString(2),
                    thumb = c.getBlob(3), source = c.getString(4), createdAt = c.getLong(5),
                    fileSize = c.getLong(6), syncState = c.getString(7) ?: "")
            }
        }
        return list
    }

    fun getById(id: Long): Entry? {
        db.rawQuery("SELECT id, type, content, thumb, source, created_at, file_size, sync_state FROM entries WHERE id = ?",
            arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return null
            return Entry(c.getLong(0), c.getString(1), c.getString(2), c.getBlob(3), c.getString(4),
                c.getLong(5), c.getLong(6), c.getString(7) ?: "")
        }
    }

    fun delete(id: Long) {
        val e = getById(id) ?: return
        db.execSQL("DELETE FROM entries WHERE id = ?", arrayOf(id.toString()))
        if (e.type == "image" || e.type == "file") File(e.content).delete()
    }

    fun clear() {
        db.execSQL("DELETE FROM entries")
        imagesDir.listFiles()?.forEach { it.delete() }
        filesDir.listFiles()?.forEach { it.delete() }
    }

    /** 图片原图字节（Content 指向的文件）。 */
    fun imageBytes(id: Long): ByteArray? {
        val e = getById(id) ?: return null
        val f = File(e.content)
        return if (f.exists()) f.readBytes() else null
    }

    /** 生成 ≤max 最长边的 PNG 缩略图（先查尺寸再按 inSampleSize 降采样解码，防大图 OOM）。 */
    fun makeThumb(bytes: ByteArray, max: Int = 200): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return null
        var sample = 1
        while (longest / sample > max * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val scale = max.toFloat() / maxOf(bmp.width, bmp.height)
        val scaled = if (scale < 1f)
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        else bmp
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
        if (scaled !== bmp) bmp.recycle()
        return out.toByteArray()
    }

    /** 直接从本地图片文件流式降采样生成缩略图。 */
    fun makeThumbFromFile(file: File, max: Int = 200): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return null
        var sample = 1
        while (longest / sample > max * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val scale = max.toFloat() / maxOf(bmp.width, bmp.height)
        val scaled = if (scale < 1f)
            Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        else bmp
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
        if (scaled !== bmp) bmp.recycle()
        return out.toByteArray()
    }
}
