package com.tools.commuterec

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri

/**
 * 围栏共享 Provider：把「当前生效地点」以 bd09 坐标暴露给 OA 定位模块。
 *
 * 背景：Android 11+ 分区存储禁止 A 应用直接写 B 应用的 Android/data 目录，
 * 因此不用"文件传递"，改用 ContentProvider 这一正规跨进程通道。
 *
 * 使用方（OA 内的 OaMock 模块）查询：
 *   content://com.tools.commuterec.sync/active
 * 返回单行：lat, lng, name, radius, coordType, source, address
 * （lat/lng 已按需转换为 bd09；address 为定位地址文案，空则由 OA 侧按 name 生成）
 *
 * 效果：在打卡助手里切换「生效地点」→ OA 打卡围栏自动跟随，无需重启、无需 adb。
 */
class FenceProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.tools.commuterec.sync"
        val URI_ACTIVE: Uri = Uri.parse("content://$AUTHORITY/active")
        private val COLUMNS =
            arrayOf("lat", "lng", "name", "radius", "coordType", "source", "address")
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val cursor = MatrixCursor(COLUMNS)
        val ctx = context ?: return cursor
        val config = ConfigRepository(ctx)
        val place = config.getActivePlace() ?: return cursor
        // 统一转换为 OA 所需坐标系（bd09ll）
        val bd = CoordTransform.toBd09(place.lat, place.lng, place.coordType)
        cursor.addRow(
            arrayOf(
                bd[0], bd[1], place.name, place.radiusMeters, "bd09", place.coordType,
                place.address
            )
        )
        return cursor
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/fence"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
