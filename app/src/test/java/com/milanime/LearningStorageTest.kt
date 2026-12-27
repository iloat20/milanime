package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LearningStorageTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun write(f: File, bytes: Int) {
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(bytes))
    }

    @Test fun dictionariesCopyIsExcludedFromLearningBytes() {
        val user = tmp.newFolder("user")
        write(File(user, "msime_user.db"), 300_000)
        write(File(user, "msime_user.db-wal"), 20_000)
        write(File(user, "msime_user.db-shm"), 32_000)
        write(File(user, "translation-glosses.db"), 10_000)
        write(File(user, ".msime_user.db.reset.1700000000000000000"), 5_000)
        write(File(user, "marker"), 8)
        // 词库工作副本：40MB + 20MB
        write(File(user, "dictionaries/abc123/msime-pinyin.db"), 40 * 1024 * 1024)
        write(File(user, "dictionaries/abc123/msime-nextword.bin"), 20 * 1024 * 1024)

        val u = LearningStorage.measure(user)
        assertEquals(367_000L, u.learningBytes)
        assertEquals(60L * 1024 * 1024, u.dictCopyBytes)
        assertEquals(8L, u.otherBytes)
        val text = LearningStorage.describe(u)
        assertTrue(text, text.startsWith("学习数据占用：358.4 KB"))
        assertFalse("不应把词库副本误报为体积偏大: $text", text.contains("体积偏大"))
        assertTrue(text, text.contains("60.0 MB 的词库工作副本"))
    }

    @Test fun warnOnlyWhenRealLearningExceeds20MB() {
        val user = tmp.newFolder("user2")
        write(File(user, "msime_user.db"), 21 * 1024 * 1024)
        write(File(user, "dictionaries/g/msime-pinyin.db"), 40 * 1024 * 1024)
        val text = LearningStorage.describe(LearningStorage.measure(user))
        assertTrue(text, text.contains("21.00 MB"))
        assertTrue(text, text.contains("体积偏大"))
    }

    @Test fun resetToNearZeroShowsSmallSize() {
        val user = tmp.newFolder("user3")
        write(File(user, "msime_user.db"), 0)
        write(File(user, "dictionaries/g/msime-pinyin.db"), 40 * 1024 * 1024)
        val text = LearningStorage.describe(LearningStorage.measure(user))
        assertTrue(text, text.startsWith("学习数据占用：0.0 KB"))
        assertFalse(text, text.contains("体积偏大"))
    }

    @Test fun missingDirIsZero() {
        val u = LearningStorage.measure(File(tmp.root, "not-exist"))
        assertEquals(0L, u.learningBytes)
        assertEquals(0L, u.dictCopyBytes)
    }

    @Test fun fileClassification() {
        assertTrue(LearningStorage.isLearningFile("msime_user.db"))
        assertTrue(LearningStorage.isLearningFile("msime_user.db-journal"))
        assertTrue(LearningStorage.isLearningFile(".msime_user.db.backup.1"))
        assertTrue(LearningStorage.isLearningFile("translation-glosses.db-wal"))
        assertFalse(LearningStorage.isLearningFile("marker"))
        assertFalse(LearningStorage.isLearningFile("msime-pinyin.db"))
    }
}