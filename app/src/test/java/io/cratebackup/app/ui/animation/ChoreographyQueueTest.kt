package io.cratebackup.app.ui.animation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多工位流水线工厂编排状态机 [ChoreographyQueueState] 单元测试。
 *
 * 重点覆盖：
 * - 正向打包主线多工位流转、前后箱同屏交接（`outgoingBox`）与静止收敛（`isSettled`）。
 * - `<100MB` 小应用 3 路并行快车道与 `>=100MB` 大应用主线双轨同步推进及纯小应用批次收敛。
 * - 反向拆箱恢复全阶段流转与失败项防卡死推进。
 * - 完整性校验（`VERIFY`）X 光扫描流转、通过/损坏分流标记以及一键跳过动画。
 */
class ChoreographyQueueTest {

    /**
     * 构造指定数量与轨道属性的测试用 [ChoreographyItem]。
     */
    private fun makeItem(
        key: String,
        isFastLane: Boolean = false
    ): ChoreographyItem = ChoreographyItem(
        key = key,
        label = key,
        iconPixelGrid = List(16) { 0xFF4FD4E4.toInt() },
        accentColors = listOf(0xFF4FD4E4.toInt(), 0xFFF2B749.toInt()),
        isFastLane = isFastLane
    )

    /**
     * 模拟 60fps 推进编排机直到收敛或达到最大帧数上限。
     */
    private fun pumpUntilSettled(
        queue: ChoreographyQueueState,
        items: List<ChoreographyItem>,
        completedKeys: Set<String>,
        failedKeys: Set<String> = emptySet(),
        isEngineFinished: Boolean = true,
        maxFrames: Int = 900
    ): Int {
        var frames = 0
        while (frames < maxFrames) {
            queue.step(
                dtSec = 1f / 60f,
                items = items,
                completedKeys = completedKeys,
                failedKeys = failedKeys,
                liveChunkIndex = 64,
                liveActiveKey = null,
                isEngineFinished = isEngineFinished,
                skipRequested = false
            )
            frames++
            if (queue.phase == ChoreographyPhase.ALL_DONE && queue.isSettled()) {
                break
            }
        }
        return frames
    }

    /**
     * 验证正向打包主线完整经历「切片 -> 跃入 -> 封箱 -> 出库 -> ALL_DONE」并在结束后完全静止收敛，
     * 同时验证多箱连续备份时前箱交接至 [OutgoingBoxSlot] 与下一箱同屏推进，防止回归为单箱割裂状态。
     */
    @Test
    fun backupMainlineAdvancesThroughAllPhasesWithMultiStationOutgoingBox() {
        val queue = ChoreographyQueueState(ChoreographyDirection.BACKUP)
        val items = listOf(makeItem("big-1"), makeItem("big-2"))
        val completed = setOf("big-1", "big-2")

        val seenPhases = mutableSetOf<ChoreographyPhase>()
        var sawOutgoingOverlap = false

        for (i in 0 until 900) {
            queue.step(
                dtSec = 1f / 60f,
                items = items,
                completedKeys = completed,
                liveChunkIndex = 64,
                liveActiveKey = null,
                isEngineFinished = true,
                skipRequested = false
            )
            seenPhases += queue.phase
            if (queue.outgoingBox.active && queue.phase == ChoreographyPhase.BACKUP_SLICE) {
                sawOutgoingOverlap = true
            }
            if (queue.phase == ChoreographyPhase.ALL_DONE && queue.isSettled()) break
        }

        assertTrue(ChoreographyPhase.BACKUP_SLICE in seenPhases)
        assertTrue(ChoreographyPhase.BACKUP_PACK_LEAP in seenPhases)
        assertTrue(ChoreographyPhase.BACKUP_SEAL in seenPhases)
        assertTrue(ChoreographyPhase.BACKUP_DISPATCH in seenPhases)
        assertTrue("前箱出库滑行与后箱切片应同屏重叠推进", sawOutgoingOverlap)
        assertEquals(ChoreographyPhase.ALL_DONE, queue.phase)
        assertEquals(2, queue.visuallyCompletedCount)
        assertTrue("收敛后应返回 isSettled=true 以便退出 withFrameNanos", queue.isSettled())
    }

    /**
     * 验证混合批次（大应用主线 + 多个 `<100MB` 小应用快车道）能同时启动最多 3 条快车道槽位，
     * 并在双轨全部完成后准确汇总 `visuallyCompletedCount` 且进入零功耗静止态，防止快车道漏计数或卡死。
     */
    @Test
    fun dualTrackBackupRunsFastLaneInParallelAlongsideMainline() {
        val queue = ChoreographyQueueState(ChoreographyDirection.BACKUP)
        val items = listOf(
            makeItem("large-app", isFastLane = false),
            makeItem("small-1", isFastLane = true),
            makeItem("small-2", isFastLane = true),
            makeItem("small-3", isFastLane = true),
            makeItem("small-4", isFastLane = true)
        )
        val allKeys = items.map { it.key }.toSet()

        var maxParallelFastLanes = 0
        for (i in 0 until 900) {
            queue.step(
                dtSec = 1f / 60f,
                items = items,
                completedKeys = allKeys,
                liveChunkIndex = 64,
                liveActiveKey = null,
                isEngineFinished = true,
                skipRequested = false
            )
            maxParallelFastLanes = maxOf(maxParallelFastLanes, queue.activeFastLaneCount())
            if (queue.phase == ChoreographyPhase.ALL_DONE && queue.isSettled()) break
        }

        assertTrue("应识别包含快车道小应用", queue.hasFastLaneItems)
        assertEquals("应同时跑满 3 条小应用并行快车道", 3, maxParallelFastLanes)
        assertEquals(ChoreographyPhase.ALL_DONE, queue.phase)
        assertEquals(items.size, queue.visuallyCompletedCount)
        assertTrue(queue.isSettled())
    }

    /**
     * 验证纯小应用批次（全部 `isFastLane = true`，无主线大应用）也能正常并行执行并收敛至 `ALL_DONE`，
     * 防止在没有大应用时状态机卡在 `IDLE` 无法结束。
     */
    @Test
    fun fastLaneOnlyBatchCompletesAndSettlesCleanly() {
        val queue = ChoreographyQueueState(ChoreographyDirection.BACKUP)
        val items = listOf(
            makeItem("tiny-1", isFastLane = true),
            makeItem("tiny-2", isFastLane = true),
            makeItem("tiny-3", isFastLane = true),
            makeItem("tiny-4", isFastLane = true)
        )
        val keys = items.map { it.key }.toSet()

        pumpUntilSettled(queue, items, completedKeys = keys, isEngineFinished = true)

        assertEquals(ChoreographyPhase.ALL_DONE, queue.phase)
        assertEquals(4, queue.visuallyCompletedCount)
        assertEquals(0, queue.activeFastLaneCount())
        assertTrue(queue.isSettled())
    }

    /**
     * 验证反向拆箱恢复模式完整经历「入场撕胶开盖 -> 立方体弹跃 -> 切片拼回图标 -> 空箱回收」，
     * 且包含失败项时不会卡死队列。
     */
    @Test
    fun restoreDirectionCompletesFullReversePipelineIncludingFailedItems() {
        val queue = ChoreographyQueueState(ChoreographyDirection.RESTORE)
        val items = listOf(makeItem("arc-ok"), makeItem("arc-fail"))

        val seenPhases = mutableSetOf<ChoreographyPhase>()
        for (i in 0 until 900) {
            queue.step(
                dtSec = 1f / 60f,
                items = items,
                completedKeys = setOf("arc-ok"),
                failedKeys = setOf("arc-fail"),
                liveChunkIndex = 64,
                liveActiveKey = null,
                isEngineFinished = true,
                skipRequested = false
            )
            seenPhases += queue.phase
            if (queue.phase == ChoreographyPhase.ALL_DONE && queue.isSettled()) break
        }

        assertTrue(ChoreographyPhase.RESTORE_ARRIVE_UNSEAL in seenPhases)
        assertTrue(ChoreographyPhase.RESTORE_UNBOX_LEAP in seenPhases)
        assertTrue(ChoreographyPhase.RESTORE_RECONSTRUCT in seenPhases)
        assertTrue(ChoreographyPhase.RESTORE_HANDOFF in seenPhases)
        assertEquals(ChoreographyPhase.ALL_DONE, queue.phase)
        assertEquals(2, queue.visuallyCompletedCount)
        assertTrue(queue.isSettled())
    }

    /**
     * 验证完整性校验（`VERIFY`）模式完整经历「滑入 -> X 光透视扫描 -> 盖章分流出库」，
     * 并在遇到损坏归档时正确置位 `currentItemCorrupted` 与出库分流标记 `divertDown`，
     * 防止损坏项被误盖绿章或阻断后续归档质检。
     */
    @Test
    fun verifyDirectionHandlesPassedAndCorruptedArchivesWithDivertFlag() {
        val queue = ChoreographyQueueState(ChoreographyDirection.VERIFY)
        val items = listOf(makeItem("verify-bad"), makeItem("verify-good"))

        val seenPhases = mutableSetOf<ChoreographyPhase>()
        var sawCorruptedFlagDuringStamp = false
        var sawOutgoingCorruptedDivert = false

        for (i in 0 until 900) {
            queue.step(
                dtSec = 1f / 60f,
                items = items,
                completedKeys = setOf("verify-good"),
                failedKeys = setOf("verify-bad"),
                liveChunkIndex = 64,
                liveActiveKey = null,
                isEngineFinished = true,
                skipRequested = false
            )
            seenPhases += queue.phase
            if (queue.phase == ChoreographyPhase.VERIFY_STAMP_DISPATCH &&
                queue.currentVisualKey(items) == "verify-bad" &&
                queue.currentItemCorrupted
            ) {
                sawCorruptedFlagDuringStamp = true
            }
            if (queue.outgoingBox.active && queue.outgoingBox.stampIsCorrupted && queue.outgoingBox.divertDown) {
                sawOutgoingCorruptedDivert = true
            }
            if (queue.phase == ChoreographyPhase.ALL_DONE && queue.isSettled()) break
        }

        assertTrue(ChoreographyPhase.VERIFY_ARRIVE in seenPhases)
        assertTrue(ChoreographyPhase.VERIFY_XRAY_SCAN in seenPhases)
        assertTrue(ChoreographyPhase.VERIFY_STAMP_DISPATCH in seenPhases)
        assertTrue("损坏归档在盖章阶段应标记为 currentItemCorrupted=true", sawCorruptedFlagDuringStamp)
        assertTrue("损坏归档交接至出库口时应开启红章与分流标记", sawOutgoingCorruptedDivert)
        assertEquals(ChoreographyPhase.ALL_DONE, queue.phase)
        assertEquals(2, queue.visuallyCompletedCount)
        assertTrue(queue.isSettled())
    }

    /**
     * 验证没有校验结论的归档能在批次仍运行时正常出库，且不盖章、不分流。
     * 防止读取失败或认证失败卡住队列，或被渲染为已通过、已损坏。
     */
    @Test
    fun inconclusiveVerificationLeavesWithoutStampBeforeBatchFinishes() {
        val queue = ChoreographyQueueState(ChoreographyDirection.VERIFY)
        val items = listOf(makeItem("unreadable"), makeItem("checking"))
        val inconclusive = setOf("unreadable")

        repeat(240) {
            queue.step(
                dtSec = 1f / 60f,
                items = items,
                completedKeys = emptySet(),
                liveChunkIndex = 0,
                liveActiveKey = "checking",
                isEngineFinished = false,
                skipRequested = false,
                neutralTerminalKeys = inconclusive
            )
            if (queue.outgoingBox.active) {
                assertEquals("checking", queue.currentVisualKey(items))
                assertEquals(1, queue.visuallyCompletedCount)
                assertEquals(0, queue.visuallySucceededCount)
                assertEquals(0, queue.visuallyFailedCount)
                assertFalse(queue.outgoingBox.showStamp)
                assertFalse(queue.outgoingBox.divertDown)
                return
            }
        }
        error("无校验结论的项未能离场")
    }

    /**
     * 验证在所有三种方向下调用一键跳过动画（`skipRequested = true`）都能立即清空在途粒子与快车道、
     * 直达 `ALL_DONE` 且 `isSettled() == true`，防止点击「跳过动画」后仍持续触发帧回调。
     */
    @Test
    fun skipRequestedImmediatelySettlesAllDirections() {
        for (dir in ChoreographyDirection.entries) {
            val queue = ChoreographyQueueState(dir)
            val items = listOf(
                makeItem("a", isFastLane = dir == ChoreographyDirection.BACKUP),
                makeItem("b", isFastLane = false)
            )
            // 先推进几帧使编排机进入活跃态。
            repeat(5) {
                queue.step(
                    dtSec = 1f / 60f,
                    items = items,
                    completedKeys = emptySet(),
                    liveChunkIndex = 12,
                    liveActiveKey = "b",
                    isEngineFinished = false,
                    skipRequested = false
                )
            }
            assertFalse(queue.isSettled())

            // 触发跳过动画。
            queue.step(
                dtSec = 1f / 60f,
                items = items,
                completedKeys = setOf("a", "b"),
                liveChunkIndex = 64,
                liveActiveKey = null,
                isEngineFinished = true,
                skipRequested = true
            )

            assertEquals(ChoreographyPhase.ALL_DONE, queue.phase)
            assertEquals(items.size, queue.visuallyCompletedCount)
            assertNull(queue.currentVisualKey(items))
            assertTrue("跳过动画后必须立即静止收敛", queue.isSettled())
        }
    }
}
