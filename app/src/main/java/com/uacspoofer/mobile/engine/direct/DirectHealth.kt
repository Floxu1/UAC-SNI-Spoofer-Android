// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine.direct

internal enum class DirectCheck { PASSIVE, RECEIVING, LIGHT, FULL }

/** All timestamps are monotonic. Only foreign outbound application bytes count. */
internal class DirectHealth {
    private var network: String? = null
    private var previous: Pair<Long, Long>? = null
    private var checkedAt = 0L
    private var fullAt = 0L
    private var verified = false
    private var failed = true

    fun radioUnavailable() {
        network = null
        previous = null
        failed = true
    }

    fun plan(now: Long, key: String?, traffic: Pair<Long, Long>?, idle: Boolean): DirectCheck {
        val old = previous
        previous = traffic
        if (key == null || network != key) {
            verified = false
            network = key
            return DirectCheck.FULL
        }
        // The baseline is sampled after every active probe, so its bytes do not count.
        if (verified && traffic != null && old != null && traffic.second - old.second >= 1024) {
            failed = false
            checkedAt = now
            return DirectCheck.RECEIVING
        }
        if (failed || now - fullAt >= 300_000) return DirectCheck.FULL
        if (traffic != null && old != null) {
            val sent = traffic.first - old.first
            val received = traffic.second - old.second
            if (sent > 0 && received == 0L) return DirectCheck.LIGHT
        }
        val interval = if (idle) 90_000L else 30_000L
        return if (now - checkedAt < interval) DirectCheck.PASSIVE else DirectCheck.LIGHT
    }

    fun checked(now: Long, check: DirectCheck, healthy: Boolean, traffic: Pair<Long, Long>?) {
        checkedAt = now
        if (check == DirectCheck.FULL && healthy) fullAt = now
        previous = traffic
        if (healthy) verified = true
        failed = !healthy
    }
}
