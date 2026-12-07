// UAC Direct integration additions.
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC Direct contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// The license identifier and additional terms cover UAC Direct contributions only.
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Pre-existing and third-party authorship, rights, and licenses are preserved.

package com.uacspoofer.mobile.ui

import com.uacspoofer.mobile.engine.pow.PowPhase
import com.uacspoofer.mobile.engine.direct.DirectPhase
import com.uacspoofer.mobile.engine.direct.DirectStatus
import com.uacspoofer.mobile.engine.direct.DirectStatusStore
import com.uacspoofer.mobile.engine.direct.OpenDirectStep
import com.uacspoofer.mobile.engine.tor.TorFlowSnapshot
import com.uacspoofer.mobile.engine.tor.TorFlowStage
import com.uacspoofer.mobile.engine.tor.TorFlowStageId
import com.uacspoofer.mobile.engine.tor.TorFlowState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectProgressModelTest {
    @Test fun openDirectFailureStaysOnTheOperationThatFailed() {
        DirectStatusStore.reset()
        try {
            DirectStatusStore.setOpenDirectStep(OpenDirectStep.AUTHENTICATING)
            DirectStatusStore.update(DirectPhase.FAILED, 0, "OpenDirect broker HTTP 403 at users/auth")
            val status = DirectStatusStore.status.value
            assertTrue(status.openRung)
            val steps = ConnectProgressModel.openDirectSteps(status, persian = true)
            assertEquals(MiniStepState.FAILED, steps[2].state)
            assertTrue(steps.drop(3).all { it.state == MiniStepState.PENDING })
            assertTrue(steps[2].detail.contains("اجازه"))
            assertEquals(MiniStepState.FAILED, ConnectProgressModel.directSteps(status)[1].state)
        } finally {
            DirectStatusStore.reset()
        }
    }

    @Test fun openDirectRetryDoesNotShowAnUnverifiedServerAsDone() {
        val status = DirectStatus(phase = DirectPhase.STARTING, openRung = true,
            openDirectStep = OpenDirectStep.CONNECTING, relayAttempt = 2, relayTotal = 5)
        val steps = ConnectProgressModel.openDirectSteps(status, persian = false)
        assertEquals(MiniStepState.RUNNING, steps[5].state)
        assertEquals(MiniStepState.PENDING, steps[6].state)
        assertTrue(steps[5].detail.contains("Server 2 of 5"))
        assertTrue(ConnectProgressModel.openDirectDetail(status, persian = true).contains("سرور 2 از 5"))
        val verifying = status.copy(phase = DirectPhase.CHECKING, openDirectStep = OpenDirectStep.VERIFYING)
        assertEquals(MiniStepState.RUNNING, ConnectProgressModel.openDirectSteps(verifying, false).last().state)
        val connected = verifying.copy(phase = DirectPhase.CONNECTED)
        assertTrue(ConnectProgressModel.openDirectSteps(connected, false).all { it.state == MiniStepState.DONE })
        assertTrue(ConnectProgressModel.directSteps(connected).all { it.state == MiniStepState.DONE })
        assertEquals(3, ConnectProgressModel.directSteps(DirectStatus()).size)
    }

    private fun snap(vararg s: Pair<TorFlowStageId, TorFlowState>): TorFlowSnapshot {
        val base = TorFlowSnapshot()
        return base.copy(stages = base.stages + s.associate { (id, st) -> id to TorFlowStage(id, st) })
    }

    @Test fun combineRules() {
        assertEquals(MiniStepState.RUNNING, ConnectProgressModel.combine(listOf(TorFlowState.DONE, TorFlowState.RUNNING)))
        assertEquals(MiniStepState.FAILED, ConnectProgressModel.combine(listOf(TorFlowState.DONE, TorFlowState.FAILED)))
        assertEquals(MiniStepState.SKIPPED, ConnectProgressModel.combine(listOf(TorFlowState.SKIPPED)))
        assertEquals(MiniStepState.DONE, ConnectProgressModel.combine(listOf(TorFlowState.DONE, TorFlowState.SKIPPED)))
        assertEquals(MiniStepState.PENDING, ConnectProgressModel.combine(listOf(TorFlowState.PENDING)))
    }

    @Test fun torMidBootstrap() {
        val steps = ConnectProgressModel.torSteps(
            snap(
                TorFlowStageId.ARCH to TorFlowState.DONE, TorFlowStageId.POOL to TorFlowState.DONE,
                TorFlowStageId.SCAN to TorFlowState.DONE, TorFlowStageId.BATCH to TorFlowState.DONE,
                TorFlowStageId.FRAGMENT to TorFlowState.SKIPPED, TorFlowStageId.PT to TorFlowState.DONE,
                TorFlowStageId.HANDSHAKE to TorFlowState.DONE, TorFlowStageId.DIRECTORY to TorFlowState.RUNNING,
                TorFlowStageId.BOOTSTRAP to TorFlowState.RUNNING,
            ),
        )
        assertEquals(
            listOf(MiniStepState.DONE, MiniStepState.DONE, MiniStepState.RUNNING, MiniStepState.PENDING, MiniStepState.PENDING),
            steps.map { it.state },
        )
        assertEquals(2, ConnectProgressModel.focusIndex(steps))
    }

    @Test fun torFailurePinned() {
        val steps = ConnectProgressModel.torSteps(snap(TorFlowStageId.ARCH to TorFlowState.DONE, TorFlowStageId.PT to TorFlowState.FAILED))
        assertEquals(MiniStepState.FAILED, steps[1].state)
        assertEquals(1, ConnectProgressModel.focusIndex(steps))
    }

    @Test fun powMapping() {
        assertEquals(
            listOf(MiniStepState.DONE, MiniStepState.RUNNING, MiniStepState.PENDING, MiniStepState.PENDING),
            ConnectProgressModel.powSteps(PowPhase.OUTER, PowPhase.OUTER).map { it.state },
        )
        assertEquals(
            listOf(MiniStepState.DONE, MiniStepState.DONE, MiniStepState.FAILED, MiniStepState.PENDING),
            ConnectProgressModel.powSteps(PowPhase.FAILED, PowPhase.INNER).map { it.state },
        )
        assertEquals(
            List(4) { MiniStepState.DONE },
            ConnectProgressModel.powSteps(PowPhase.CONNECTED, PowPhase.CONNECTED).map { it.state },
        )
    }

    @Test fun elapsedFormat() {
        assertEquals("0:07", ConnectProgressModel.formatElapsed(7_400))
        assertEquals("1:05", ConnectProgressModel.formatElapsed(65_000))
    }
}
