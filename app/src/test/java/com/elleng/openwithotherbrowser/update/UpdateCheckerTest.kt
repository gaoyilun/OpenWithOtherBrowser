package com.elleng.openwithotherbrowser.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 护栏：UpdateChecker.isNewer 的纯版本比较逻辑（只比 versionCode 单调整数）。
 * 不依赖 Android 框架，可在本地 JVM 直接运行。
 */
class UpdateCheckerTest {

    @Test
    fun newerWhenRemoteGreater() {
        assertTrue(UpdateChecker.isNewer(5, 4))
        assertTrue(UpdateChecker.isNewer(100, 1))
    }

    @Test
    fun notNewerWhenEqualOrLess() {
        assertFalse(UpdateChecker.isNewer(4, 5))
        assertFalse(UpdateChecker.isNewer(5, 5))
        assertFalse(UpdateChecker.isNewer(0, 0))
    }
}
