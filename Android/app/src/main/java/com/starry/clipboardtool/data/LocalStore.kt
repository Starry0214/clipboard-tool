package com.starry.clipboardtool.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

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
                pinned INTEGER NOT NULL DEFAULT 0,
                file_size INTEGER NOT NULL DEFAULT 0,
                sync_state TEXT NOT NULL DEFAULT ''
            );
            """.trimIndent())
        // 存量库迁移：补 pinned / file_size / sync_state 列与索引（幂等）
        val cols = HashSet<String>()
        db.rawQuery("PRAGMA table_info(entries)", null).use { c ->
            while (c.moveToNext()) cols.add(c.getString(1))
        }
        if ("pinned" !in cols) {
            db.execSQL("ALTER TABLE entries ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
        }
        if ("file_size" !in cols) {
            db.execSQL("ALTER TABLE entries ADD COLUMN file_size INTEGER NOT NULL DEFAULT 0")
        }
        if ("sync_state" !in cols) {
            db.execSQL("ALTER TABLE entries ADD COLUMN sync_state TEXT NOT NULL DEFAULT ''")
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_hash ON entries(hash)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_entries_created_at ON entries(created_at DESC)")
    }

    /** 更新条目同步状态（"" | local_only_oversize | syncing | manual_synced）。 */
    fun updateSyncState(id: Long, state: String) {
        db.execSQL("UPDATE entries SET sync_state = ? WHERE id = ?", arrayOf(state, id))
    }

    /** 保存剪贴板图片：可读文件名（剪贴板_时间戳.png）而非 UUID——列表显示名称时避免哈希值；
     * 同一秒多张图追加 (1)/(2) 后缀。同步/分享的图片有原始名时走 saveRemoteFile。 */
    fun saveImageFile(bytes: ByteArray): String {
        val stem = "剪贴板_${System.currentTimeMillis() / 1000}"
        var f = File(imagesDir, "$stem.png")
        var i = 1
        while (f.exists()) {
            f = File(imagesDir, "$stem ($i).png")
            i++
        }
        f.writeBytes(bytes)
        return f.absolutePath
    }

    /** 保存远端/分享文件：优先原始文件名，仅重名时追加 (1)/(2) 后缀（不再默认带 UUID 前缀）。 */
    fun saveRemoteFile(name: String, bytes: ByteArray): String {
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        var f = File(filesDir, safe)
        if (!f.exists()) {
            f.writeBytes(bytes)
            return f.absolutePath
        }
        val stem = safe.substringBeforeLast('.', safe)
        val ext = if ('.' in safe) safe.substringAfterLast('.') else ""
        var i = 1
        while (true) {
            f = File(filesDir, if (ext.isEmpty()) "$stem ($i)" else "$stem ($i).$ext")
            if (!f.exists()) {
                f.writeBytes(bytes)
                return f.absolutePath
            }
            i++
        }
    }

    /** 新增条目，按哈希去重（图片按原图字节、其余按 type\0content）；重复则刷新时间并返回 false。
     * 命中去重时自愈缩略图：旧版本入库的分享图片 thumb=null（当时 readShare 未生成），列表永远显示「图」占位——
     * 再次分享同一张图即补上（2026-09-14 用户实测踩中）。 */
    fun add(e: Entry): Boolean {
        val hash = hashOf(e)
        if (exists(hash)) {
            if (e.thumb != null) backfillThumbByHash(hash, e.thumb)
            touch(hash)
            return false
        }
        return insert(e, hash)
    }

    /** 不存在才插入；已存在直接返回 false（不刷新时间）——同步补拉用，避免已存在条目被反复 touch 移顶。
     * 命中去重时自愈缩略图：旧版本入库的条目可能 thumb=null（分享/接收路径当时未生成），列表永远显示「图」占位。 */
    fun addIfAbsent(e: Entry): Boolean {
        val hash = hashOf(e)
        if (exists(hash)) {
            if (e.thumb != null) backfillThumbByHash(hash, e.thumb)
            return false
        }
        return insert(e, hash)
    }

    /** 按 hash 给缺失缩略图的图片条目回填（仅 thumb IS NULL 时写，幂等）。 */
    fun backfillThumbByHash(hash: String, thumb: ByteArray) {
        db.execSQL("UPDATE entries SET thumb = ? WHERE hash = ? AND type = 'image' AND thumb IS NULL",
            arrayOf(thumb, hash))
    }

    /** 按 id 补缩略图（UI 按需自愈用，仅 thumb IS NULL 时写）。 */
    fun backfillThumbById(id: Long, thumb: ByteArray) {
        db.execSQL("UPDATE entries SET thumb = ? WHERE id = ? AND thumb IS NULL",
            arrayOf(thumb, id.toString()))
    }

    /** 历史条目保留上限（与电脑端 MaxEntries=500 对齐；置顶条目不受上限影响）。 */
    @Volatile var maxEntries: Int = 500

    private fun insert(e: Entry, hash: String): Boolean {
        val size = if (e.fileSize > 0) e.fileSize else if (e.type == "image" || e.type == "file") {
            val f = File(e.content)
            if (f.exists()) f.length() else 0L
        } else 0L
        db.execSQL(
            "INSERT INTO entries (type, content, hash, thumb, source, created_at, file_size, sync_state) VALUES (?,?,?,?,?,?,?,?)",
            arrayOf(e.type, e.content, hash, e.thumb, e.source, e.createdAt, size, e.syncState))
        trim()
        return true
    }

    /** 裁剪超出上限的最旧非置顶条目，并删除对应的本地图片/文件副本（置顶条目受保护）。 */
    fun trim(max: Int = maxEntries): Int {
        val limit = max.coerceAtLeast(1)
        val files = mutableListOf<String>()
        db.rawQuery(
            """SELECT content FROM entries
               WHERE pinned = 0 AND type IN ('image', 'file') AND id NOT IN (
                   SELECT id FROM entries ORDER BY pinned DESC, created_at DESC LIMIT ?
               )""",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) files += c.getString(0)
        }
        val stmt = db.compileStatement(
            """DELETE FROM entries WHERE pinned = 0 AND id NOT IN (
                   SELECT id FROM entries ORDER BY pinned DESC, created_at DESC LIMIT ?
               )"""
        )
        stmt.bindLong(1, limit.toLong())
        val deleted = stmt.executeUpdateDelete()
        stmt.close()
        for (p in files) {
            try { File(p).delete() } catch (_: Exception) {}
        }
        return deleted
    }

    /** 跨端同步用内容哈希（与服务器/Windows 算法一致：文本 type\0content、图片字节）。 */
    fun hashForSync(e: Entry): String = hashOf(e)

    /** 跨端同步身份哈希：优先用入库时记录的原始内容哈希（文件被外部改写/自愈重写后仍与服务器一致）；
     * 旧数据若存的是路径降级哈希（文件不可读时产生，等于 sha256(content 字符串)）则识别丢弃；
     * 文件在时按内容重算，否则返回 null（调用方不发，避免发路径哈希）。 */
    fun syncHashFor(e: Entry): String? {
        val stored = e.hash
        if (stored.isNotEmpty()) {
            val pathFallback = MessageDigest.getInstance("SHA-256")
                .digest(e.content.toByteArray()).joinToString("") { "%02x".format(it) }
            if (!stored.equals(pathFallback, ignoreCase = true)) return stored
        }
        return if (e.type == "image" || e.type == "file") {
            val f = File(e.content)
            if (f.exists()) hashOf(e) else null
        } else {
            hashOf(e)
        }
    }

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
        // 图片/文件按内容字节去重（文件路径每次同步生成新 UUID，按路径哈希会重复入库）
        val bytes = if (e.type == "image" || e.type == "file") {
            val f = File(e.content)
            if (f.exists()) f.readBytes() else e.content.toByteArray()
        } else {
            "${e.type}\u0000${e.content}".toByteArray()
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun exists(hash: String): Boolean {
        db.rawQuery("SELECT COUNT(*) FROM entries WHERE hash = ?", arrayOf(hash)).use {
            return it.moveToFirst() && it.getLong(0) > 0
        }
    }

    /** 按内容哈希反查条目（待发队列补传定位 content 用）；无则 null。 */
    fun findByHash(hash: String): Entry? {
        db.rawQuery("SELECT id, type, content, hash, thumb, source, created_at, pinned, file_size, sync_state FROM entries WHERE hash = ?",
            arrayOf(hash)).use { c ->
            if (!c.moveToFirst()) return null
            return Entry(c.getLong(0), c.getString(1), c.getString(2), c.getBlob(4), c.getString(5), c.getString(3), c.getLong(6),
                pinned = c.getInt(7) != 0, fileSize = c.getLong(8), syncState = c.getString(9))
        }
    }

    /** 按 hash 判断图片/文件实体的文件是否仍存在（补传前判据：DB 行在但文件失 = 不可恢复）。 */
    fun contentFileExists(hash: String): Boolean {
        db.rawQuery("SELECT type, content FROM entries WHERE hash = ?", arrayOf(hash)).use { c ->
            if (!c.moveToFirst()) return false
            val type = c.getString(0)
            val content = c.getString(1)
            if (type != "image" && type != "file") return true
            return content.isNotEmpty() && File(content).exists()
        }
    }

    /** 是否存在该内容哈希的条目（待发队列幂等去重/远端删除判断用）。 */
    fun existsByHash(hash: String): Boolean = exists(hash)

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
        val sql = "SELECT id, type, content, hash, thumb, source, created_at, pinned, file_size, sync_state FROM entries" +
            (if (where.isEmpty()) "" else " WHERE ${where.joinToString(" AND ")}") +
            " ORDER BY pinned DESC, created_at DESC"
        val list = mutableListOf<Entry>()
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                list += Entry(
                    id = c.getLong(0), type = c.getString(1), content = c.getString(2),
                    hash = c.getString(3), thumb = c.getBlob(4), source = c.getString(5), createdAt = c.getLong(6),
                    pinned = c.getInt(7) != 0, fileSize = c.getLong(8), syncState = c.getString(9))
            }
        }
        return list
    }

    fun getById(id: Long): Entry? {
        db.rawQuery("SELECT id, type, content, hash, thumb, source, created_at, pinned, file_size, sync_state FROM entries WHERE id = ?",
            arrayOf(id.toString())).use { c ->
            if (!c.moveToFirst()) return null
            return Entry(c.getLong(0), c.getString(1), c.getString(2), c.getBlob(4), c.getString(5), c.getString(3), c.getLong(6),
                pinned = c.getInt(7) != 0, fileSize = c.getLong(8), syncState = c.getString(9))
        }
    }

    fun delete(id: Long) {
        val e = getById(id) ?: return
        db.execSQL("DELETE FROM entries WHERE id = ?", arrayOf(id.toString()))
        if (e.type == "image" || e.type == "file") File(e.content).delete()
    }

    fun clear() {
        // 保留置顶条目（与 Windows 端语义一致）；其文件由 cleanupOrphanFiles 保留
        db.execSQL("DELETE FROM entries WHERE pinned = 0")
        cleanupOrphanFiles()
    }

    fun setPinned(id: Long, pinned: Boolean) {
        db.execSQL("UPDATE entries SET pinned = ? WHERE id = ?",
            arrayOf(if (pinned) 1 else 0, id.toString()))
    }

    fun setPinnedByHash(hash: String, pinned: Boolean) {
        db.execSQL("UPDATE entries SET pinned = ? WHERE hash = ?",
            arrayOf(if (pinned) 1 else 0, hash))
    }

    /** 清理 images/files 目录中数据库已无对应条目的孤儿文件（历史 bug 残留），启动时调用一次。 */
    fun cleanupOrphanFiles() {
        val referenced = HashSet<String>()
        db.rawQuery("SELECT content FROM entries WHERE type IN ('image','file')", null).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(0)
                if (p.isNotEmpty()) referenced.add(p)
            }
        }
        for (dir in listOf(imagesDir, filesDir)) {
            dir.listFiles()?.forEach { f ->
                if (f.absolutePath !in referenced) {
                    try { f.delete() } catch (_: Exception) {}
                }
            }
        }
    }

    /** 存储占用总字节数（数据库 + 图片 + 文件）。 */
    fun storageUsage(): Long {
        var total = File(db.path).length()
        total += imagesDir.listFiles()?.sumOf { it.length() } ?: 0
        total += filesDir.listFiles()?.sumOf { it.length() } ?: 0
        return total
    }

    /** 图片原图字节（Content 指向的文件）。 */
    fun imageBytes(id: Long): ByteArray? {
        val e = getById(id) ?: return null
        val f = File(e.content)
        return if (f.exists()) f.readBytes() else null
    }

    /** 图片扩展名判断（与 Windows ClipboardMonitor.IsImageExt / SyncService.IsImageName 一致）。 */
    private fun isImageExt(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "tiff")
    }

    /** 生成 ≤max 最长边的 PNG 缩略图；透明 PNG 先合成白色背景（列表/预览黑底显示为白）。
     * 大图（如相册 9MP+ JPEG）先 inSampleSize 预采样再解码，避免全尺寸解码 OOM/失败返回 null（列表变"图"字占位）。 */
    fun makeThumb(bytes: ByteArray, max: Int = 200): ByteArray? {
        // 第一步：只读边界，算 2 的幂采样率（目标解码像素 ≤ max*max*4 即解码边长≤2*max 量级）
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= max && bounds.outHeight / (sample * 2) >= max) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        var scaled: Bitmap? = null
        var output: Bitmap? = null
        return try {
            val scale = max.toFloat() / maxOf(bmp.width, bmp.height)
            scaled = if (scale < 1f)
                Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
            else bmp
            // 透明 PNG 缩略图合成白色背景：Compose 渲染透明位图时透明区域显示为黑底，观感错误
            output = if (scaled.hasAlpha()) compositeOnWhite(scaled) else scaled
            val out = ByteArrayOutputStream()
            output.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        } finally {
            if (output != null && output !== scaled && output !== bmp) output.recycle()
            if (scaled != null && scaled !== bmp) scaled.recycle()
            bmp.recycle()
        }
    }

    /** 在白色背景上合成位图（透明区域变白，内容保留）。 */
    private fun compositeOnWhite(src: Bitmap): Bitmap {
        val result = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(result)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(src, 0f, 0f, null)
        return result
    }

    /** 启动自愈：①补缺失缩略图（历史/异常导致 thumb=null，如大图解码失败落库的条目）；
     * ②修复 alpha 全 0 的历史图片（Windows 端旧版同步来的剪贴板 DIB 位图 alpha 不可信）。
     * 大图全部走采样解码（makeThumb 内部），避免全尺寸解码 OOM。启动时调用一次。 */
    fun repairTransparentImages() {
        // 超过 1600 万像素的图片跳过整图 alpha 修复（不可能是旧版剪贴板 DIB 截图），避免 OOM
        val maxAlphaScanPixels = 16_000_000L
        // 超过 25 MiB 的文件跳过 f.readBytes() 整文件读入内存
        val maxReadBytes = 25L * 1024L * 1024L
        // ①②（thumb 缺失/alpha 全 0）只需扫 image；③ file 条目改判图片要扫 file——一次遍历 type IN (image,file)
        db.rawQuery("SELECT id, type, content, thumb FROM entries WHERE type IN ('image','file')", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val type = c.getString(1)
                val content = c.getString(2)
                val hasThumb = !c.isNull(3)
                try {
                    val f = File(content)
                    if (!f.exists()) continue
                    val fileLen = f.length()
                    if (fileLen <= 0L) continue
                    // 先仅探测图片尺寸，不把原图字节或全尺寸位图读进内存
                    if (type == "file" && !isImageExt(f.name)) continue
                    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.absolutePath, probe)
                    if (probe.outWidth <= 0 || probe.outHeight <= 0) continue
                    // ③ 历史误分类：file 条目实为图片（Windows 旧版把手机 clip_file 携带的图片盲按 file 入库，
                    //    无缩略图显示「图」字占位）→ 按扩展名改判 image + 补缩略图；hash 不动（同为文件字节哈希）。
                    //    解码失败（假图/WPS 加密媒体）保持 file 不动。与 Windows RepairFileImages 同构。
                    if (type == "file") {
                        if (fileLen > maxReadBytes) continue
                        val thumb = makeThumb(f.readBytes()) ?: continue
                        db.execSQL("UPDATE entries SET type = 'image', thumb = ? WHERE id = ?",
                            arrayOf(thumb, id.toString()))
                        continue
                    }
                    // ① thumb 缺失 → 直接补（makeThumb 内部采样解码，大图安全）
                    if (!hasThumb) {
                        if (fileLen > maxReadBytes) continue
                        val thumb = makeThumb(f.readBytes())
                        if (thumb != null) {
                            db.execSQL("UPDATE entries SET thumb = ? WHERE id = ?", arrayOf(thumb, id.toString()))
                        }
                        continue // 不透明图补完即可；透明图由 makeThumb 合成白底，无需再走 alpha 分支
                    }
                    // ② alpha 修复（仅对已有 thumb 且为可能含 alpha 的 PNG/WebP，跳过 JPEG 避免无意义全尺寸解码）
                    val mime = probe.outMimeType
                    if (mime != "image/png" && mime != "image/webp") continue
                    val pixels = probe.outWidth.toLong() * probe.outHeight.toLong()
                    if (pixels <= 0L || pixels > maxAlphaScanPixels) continue
                    val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: continue
                    val allZero = try {
                        if (!bmp.hasAlpha()) {
                            false
                        } else {
                            // 逐行扫描 alpha，避免整图分配 IntArray(width * height) 触发 OOM
                            val row = IntArray(bmp.width)
                            var zero = true
                            outer@ for (y in 0 until bmp.height) {
                                bmp.getPixels(row, 0, bmp.width, 0, y, bmp.width, 1)
                                for (x in row.indices) {
                                    if (android.graphics.Color.alpha(row[x]) != 0) {
                                        zero = false
                                        break@outer
                                    }
                                }
                            }
                            zero
                        }
                    } finally {
                        bmp.recycle()
                    }
                    if (!allZero) continue
                    // alpha 全 0：剪贴板 DIB 不可信 alpha——丢弃 alpha 保留 RGB（与 Windows 端 Bgr24 直通等效）。
                    // 用 inPremultiplied=false 重新解码，getPixels 才能拿到未预乘的 RGB（否则 alpha=0 时 RGB 已被预乘为 0）
                    val opts = BitmapFactory.Options().apply { inPremultiplied = false }
                    val raw = BitmapFactory.decodeFile(f.absolutePath, opts) ?: continue
                    val outBytes = try {
                        val w = raw.width
                        val h = raw.height
                        val opaque = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        try {
                            val row = IntArray(w)
                            for (y in 0 until h) {
                                raw.getPixels(row, 0, w, 0, y, w, 1)
                                for (x in row.indices) row[x] = row[x] or 0xFF000000.toInt()
                                opaque.setPixels(row, 0, w, 0, y, w, 1)
                            }
                            val out = ByteArrayOutputStream()
                            opaque.compress(Bitmap.CompressFormat.PNG, 100, out)
                            out.toByteArray()
                        } finally {
                            opaque.recycle()
                        }
                    } finally {
                        raw.recycle()
                    }
                    f.writeBytes(outBytes)
                    val thumb = makeThumb(outBytes)
                    if (thumb != null) {
                        db.execSQL("UPDATE entries SET thumb = ? WHERE id = ?",
                            arrayOf(thumb, id.toString()))
                    }
                } catch (_: OutOfMemoryError) {
                    // 单张异常大图 OOM 不应导致启动自愈线程崩溃杀进程
                } catch (_: Exception) { }
            }
        }
    }
}
