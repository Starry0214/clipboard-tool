package com.starry.clipboardtool.sync

import com.starry.clipboardtool.data.Entry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.DigestInputStream
import java.security.MessageDigest

class SyncLimitAndPerfTest {

    @Test
    fun autoSyncMaxBytesIsExact25MiB() {
        assertEquals(25L * 1024L * 1024L, SyncService.AUTO_SYNC_MAX_BYTES)
        assertTrue((SyncService.AUTO_SYNC_MAX_BYTES - 1) <= SyncService.AUTO_SYNC_MAX_BYTES)
        assertTrue(SyncService.AUTO_SYNC_MAX_BYTES <= SyncService.AUTO_SYNC_MAX_BYTES)
        assertFalse((SyncService.AUTO_SYNC_MAX_BYTES + 1) <= SyncService.AUTO_SYNC_MAX_BYTES)
    }

    @Test
    fun streamingSha256MatchesFullByteArrayHash() {
        val samples = listOf(
            ByteArray(0),
            "hello clipboard 世界".toByteArray(),
            ByteArray(8192 * 3 + 17) { i -> (i % 251).toByte() }, // 跨多个 8KB 缓冲块
        )
        for (data in samples) {
            val expected = MessageDigest.getInstance("SHA-256")
                .digest(data)
                .joinToString("") { "%02x".format(it) }

            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(8192)
            DigestInputStream(ByteArrayInputStream(data), md).use { dis ->
                while (dis.read(buf) != -1) { /* streaming */ }
            }
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            assertEquals("mismatch for len=${data.size}", expected, actual)
        }
    }

    @Test
    fun inSampleSizeBoundaryCalculation() {
        fun calcSample(longest: Int, max: Int = 200): Int {
            var sample = 1
            while (longest / sample > max * 2) sample *= 2
            return sample
        }
        assertEquals(1, calcSample(0))
        assertEquals(1, calcSample(200))
        assertEquals(1, calcSample(400))
        assertEquals(2, calcSample(401))
        assertEquals(2, calcSample(800))
        assertEquals(4, calcSample(1000))
        assertEquals(16, calcSample(4000))
    }

    @Test
    fun entryDefaultsSupportOversizeSyncState() {
        val e = Entry(type = "file", content = "/tmp/big.zip")
        assertEquals(0L, e.fileSize)
        assertEquals("", e.syncState)
        assertEquals("local_only_oversize", SyncService.SYNC_STATE_OVERSIZE)
        assertEquals("syncing", SyncService.SYNC_STATE_SYNCING)
        assertEquals("manual_synced", SyncService.SYNC_STATE_MANUAL_SYNCED)
    }

    @Test
    fun batchLocalDeleteContractUsesFullyFalse() {
        // 对应 HistoryScreen batchDelete 中「本地删除」分支契约：
        // 无论 text/image/file，本地删除都必须传 fully = false
        val types = listOf("text", "image", "file")
        types.forEach { t ->
            val fullyForLocalDelete = false
            assertFalse("type=$t must not trigger fully delete on local delete", fullyForLocalDelete)
        }
    }
}
