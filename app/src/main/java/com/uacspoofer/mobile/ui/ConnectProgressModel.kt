// UAC Direct integration additions.
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC Direct contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// The license identifier and additional terms cover UAC Direct contributions only.
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Pre-existing and third-party authorship, rights, and licenses are preserved.

package com.uacspoofer.mobile.ui

import com.uacspoofer.mobile.auto.AutoBootstrapSnapshot
import com.uacspoofer.mobile.auto.AutoStage
import com.uacspoofer.mobile.auto.AutoStageState
import com.uacspoofer.mobile.engine.pow.PowPhase
import com.uacspoofer.mobile.engine.direct.DirectPhase
import com.uacspoofer.mobile.engine.direct.DirectStatus
import com.uacspoofer.mobile.engine.direct.OpenDirectStep
import com.uacspoofer.mobile.engine.tor.TorFlowSnapshot
import com.uacspoofer.mobile.engine.tor.TorFlowStageId
import com.uacspoofer.mobile.engine.tor.TorFlowState

enum class MiniStepState { PENDING, RUNNING, DONE, FAILED, SKIPPED }

data class MiniStep(
    val key: String,
    val english: String,
    val persian: String,
    val state: MiniStepState,
    val detail: String = "",
)

/** Pure mapping of engine live state into the compact connect stepper (unit-tested). */
object ConnectProgressModel {

    private data class Group(val key: String, val english: String, val persian: String, val ids: List<TorFlowStageId>)

    private val torGroups = listOf(
        Group("bridges", "Bridges", "پل‌ها", listOf(TorFlowStageId.ARCH, TorFlowStageId.POOL, TorFlowStageId.SCAN, TorFlowStageId.BATCH)),
        Group("transport", "Transport", "انتقال", listOf(TorFlowStageId.FRAGMENT, TorFlowStageId.PT, TorFlowStageId.HANDSHAKE)),
        Group("directory", "Directory", "دایرکتوری", listOf(TorFlowStageId.DIRECTORY, TorFlowStageId.BOOTSTRAP)),
        Group("circuits", "Circuits", "مدارها", listOf(TorFlowStageId.CIRCUITS)),
        Group("tunnel", "Tunnel", "تونل", listOf(TorFlowStageId.TUN)),
    )

    fun combine(states: List<TorFlowState>): MiniStepState = when {
        states.isEmpty() -> MiniStepState.PENDING
        states.any { it == TorFlowState.RUNNING } -> MiniStepState.RUNNING
        states.any { it == TorFlowState.FAILED } -> MiniStepState.FAILED
        states.all { it == TorFlowState.SKIPPED } -> MiniStepState.SKIPPED
        states.all { it == TorFlowState.DONE || it == TorFlowState.SKIPPED } -> MiniStepState.DONE
        states.any { it == TorFlowState.DONE } -> MiniStepState.RUNNING
        else -> MiniStepState.PENDING
    }

    fun torSteps(snap: TorFlowSnapshot): List<MiniStep> {
        val raw = torGroups.map { g ->
            val stages = g.ids.map { snap.stage(it) }
            val state = combine(stages.map { it.state })
            val detail = (stages.lastOrNull { it.state == TorFlowState.FAILED }
                ?: stages.lastOrNull { it.state == TorFlowState.RUNNING }
                ?: stages.lastOrNull { it.state == TorFlowState.DONE })?.detail.orEmpty()
            MiniStep(g.key, g.english, g.persian, state, detail)
        }
        // Partial group (some done, rest pending) counts as done once a later group has started.
        val lastStarted = raw.indexOfLast { it.state != MiniStepState.PENDING && it.state != MiniStepState.SKIPPED }
        return raw.mapIndexed { i, s ->
            if (s.state == MiniStepState.RUNNING && i < lastStarted &&
                torGroups[i].ids.all { snap.stage(it).state != TorFlowState.RUNNING }
            ) s.copy(state = MiniStepState.DONE) else s
        }
    }

    private val powOrder = listOf(PowPhase.STARTING, PowPhase.OUTER, PowPhase.INNER, PowPhase.BRIDGING)
    private val powLabels = listOf(
        Triple("start", "Start", "شروع"),
        Triple("outer", "Outer", "لایه بیرونی"),
        Triple("inner", "Inner", "لایه درونی"),
        Triple("bridge", "Bridge", "پل"),
    )

    /** [lastActive] is the last non-failed phase seen, so a failure can be pinned to its stage. */
    fun powSteps(phase: PowPhase, lastActive: PowPhase): List<MiniStep> {
        val failed = phase == PowPhase.FAILED
        val pos = when (val p = if (failed) lastActive else phase) {
            PowPhase.CONNECTED -> powOrder.size
            PowPhase.IDLE, PowPhase.FAILED -> 0
            else -> powOrder.indexOf(p).coerceAtLeast(0)
        }
        return powLabels.mapIndexed { i, (k, en, fa) ->
            val st = when {
                i < pos -> MiniStepState.DONE
                i == pos && failed -> MiniStepState.FAILED
                i == pos -> MiniStepState.RUNNING
                else -> MiniStepState.PENDING
            }
            MiniStep(k, en, fa, st)
        }
    }

    /** Engine 1 Auto bootstrap stages (operator, list, clean IP, test, connect). */
    fun autoSteps(snap: AutoBootstrapSnapshot): List<MiniStep> = AutoStage.values().map { stage ->
        val state = when (snap.state(stage)) {
            AutoStageState.PENDING -> MiniStepState.PENDING
            AutoStageState.RUNNING -> MiniStepState.RUNNING
            AutoStageState.DONE -> MiniStepState.DONE
            AutoStageState.FAILED -> MiniStepState.FAILED
            AutoStageState.SKIPPED -> MiniStepState.SKIPPED
        }
        MiniStep(stage.key, stage.english, stage.persian, state, snap.details[stage].orEmpty())
    }

    private val directStages = listOf(
        DirectPhase.BUILDING to Triple("config", "Prepare", "آماده‌سازی"),
        DirectPhase.SCANNING to Triple("scan", "Check IPs", "بررسی IP"),
        DirectPhase.STARTING to Triple("core", "Connect", "اتصال"),
        DirectPhase.CHECKING to Triple("check", "Verify", "تأیید"),
    )

    /** Engine 4 (UAC Direct) steps. */
    fun directSteps(status: DirectStatus): List<MiniStep> {
        val step = status.openDirectStep
            ?: return directSteps(status.phase, status.lastActivePhase, status.ipScan != null)
        val position = if (status.phase == DirectPhase.CONNECTED) 4 else when (step) {
            OpenDirectStep.NETWORK, OpenDirectStep.IDENTITY -> 0
            OpenDirectStep.AUTHENTICATING, OpenDirectStep.SERVERS, OpenDirectStep.VALIDATING -> 1
            OpenDirectStep.CONNECTING -> 2
            OpenDirectStep.VERIFYING -> 3
        }
        val labels = listOf(
            Triple("prepare", "Prepare", "آماده‌سازی"),
            Triple("permission", "Permission", "مجوز"),
            Triple("connect", "Connect", "اتصال"),
            Triple("verify", "Internet", "اینترنت"),
        )
        return labels.mapIndexed { index, label ->
            MiniStep(label.first, label.second, label.third,
                if (index < position) MiniStepState.DONE
                else if (index > position) MiniStepState.PENDING
                else if (status.phase == DirectPhase.FAILED) MiniStepState.FAILED else MiniStepState.RUNNING)
        }
    }

    fun openDirectSteps(status: DirectStatus, persian: Boolean): List<MiniStep> {
        val active = status.openDirectStep ?: return emptyList()
        return OpenDirectStep.entries.map { step ->
            val state = when {
                status.phase == DirectPhase.CONNECTED || step.ordinal < active.ordinal -> MiniStepState.DONE
                step.ordinal > active.ordinal -> MiniStepState.PENDING
                status.phase == DirectPhase.FAILED -> MiniStepState.FAILED
                else -> MiniStepState.RUNNING
            }
            MiniStep(step.name, step.english, step.persian, state,
                if (step == active) openDirectDetail(status, persian)
                else if (persian) step.persianDetail else step.englishDetail)
        }
    }

    fun openDirectDetail(status: DirectStatus, persian: Boolean): String {
        if (status.phase == DirectPhase.CONNECTED) return if (persian)
            "اتصال آماده است؛ پاسخ سایت امن و دسترسی به اینترنت از مسیر سرور تأیید شد."
        else "Connected. A secure web response and internet access through the server were verified."
        if (status.phase == DirectPhase.FAILED) {
            val detail = status.detail.lowercase(java.util.Locale.ROOT)
            return when {
                "http 403" in detail -> if (persian) "سرویس به این دستگاه اجازهٔ اتصال نداد." else "The service did not authorize this device."
                "http 429" in detail || "retry delay" in detail -> if (persian)
                    "سرویس درخواست کرده کمی صبر کنید و دوباره تلاش کنید." else "The service asked you to wait before trying again."
                "http 503" in detail -> if (persian) "سرویس فعلاً آمادهٔ پاسخ‌گویی نیست. کمی بعد دوباره امتحان کنید."
                    else "The service is temporarily unavailable. Try again shortly."
                "signature" in detail -> if (persian) "اطلاعات سرور قابل تأیید نبود و برای حفاظت از اتصال پذیرفته نشد."
                    else "Server information could not be authenticated, so it was rejected."
                "active internet" in detail -> if (persian) "اینترنت فعال و قابل استفاده پیدا نشد. اتصال شبکه را بررسی کنید."
                    else "No usable internet connection was found. Check your network connection."
                "no compatible" in detail -> if (persian) "برای انتخاب فعلی، سرور قابل استفاده‌ای دریافت نشد. دوباره تلاش کنید یا کشور دیگری انتخاب کنید."
                    else "No usable server was returned for your selection. Retry or choose another country."
                else -> if (persian) "این مرحله با موفقیت تمام نشد. اتصال اینترنت را بررسی کنید و دوباره تلاش کنید."
                    else "This step did not complete. Check your internet connection and try again."
            }
        }
        val step = status.openDirectStep ?: OpenDirectStep.NETWORK
        val description = if (persian) step.persianDetail else step.englishDetail
        return if (step in listOf(OpenDirectStep.CONNECTING, OpenDirectStep.VERIFYING) && status.relayAttempt > 0) {
            val attempt = if (persian) "سرور ${status.relayAttempt} از ${status.relayTotal}." else "Server ${status.relayAttempt} of ${status.relayTotal}."
            "$attempt $description"
        } else description
    }

    fun directSteps(phase: DirectPhase, lastActive: DirectPhase, scanIps: Boolean): List<MiniStep> {
        val stages = directStages.filter { scanIps || it.first != DirectPhase.SCANNING }
        val failed = phase == DirectPhase.FAILED
        val pos = when (val p = if (failed) lastActive else phase) {
            DirectPhase.CONNECTED -> stages.size
            DirectPhase.IDLE, DirectPhase.FAILED -> 0
            else -> stages.indexOfFirst { it.first == p }.coerceAtLeast(0)
        }
        return stages.mapIndexed { i, (_, label) ->
            val st = when {
                i < pos -> MiniStepState.DONE
                i == pos && failed -> MiniStepState.FAILED
                i == pos -> MiniStepState.RUNNING
                else -> MiniStepState.PENDING
            }
            MiniStep(label.first, label.second, label.third, st)
        }
    }

    /** Index of the step the card highlights. */
    fun focusIndex(steps: List<MiniStep>): Int {
        if (steps.isEmpty()) return -1
        steps.indexOfFirst { it.state == MiniStepState.FAILED }.let { if (it >= 0) return it }
        steps.indexOfLast { it.state == MiniStepState.RUNNING }.let { if (it >= 0) return it }
        steps.indexOfFirst { it.state == MiniStepState.PENDING }.let { if (it >= 0) return it }
        return steps.lastIndex
    }

    fun progress(steps: List<MiniStep>): Float {
        if (steps.isEmpty()) return 0f
        val done = steps.count { it.state == MiniStepState.DONE || it.state == MiniStepState.SKIPPED }
        val running = if (steps.any { it.state == MiniStepState.RUNNING }) 0.5f else 0f
        return ((done + running) / steps.size).coerceIn(0f, 1f)
    }

    fun formatElapsed(ms: Long): String {
        val s = ms.coerceAtLeast(0L) / 1000L
        return "%d:%02d".format(s / 60, s % 60)
    }
}
