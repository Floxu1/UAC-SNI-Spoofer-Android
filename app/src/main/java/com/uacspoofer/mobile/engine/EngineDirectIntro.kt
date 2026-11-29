// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine

/**
 * Open on Direct once when installing or updating to 2.1.4.
 * Later launches keep whatever the user last picked.
 */
internal object EngineDirectIntro {
    const val FLAG_KEY = "direct_intro_214"

    fun resolve(stored: EngineMode, introApplied: Boolean): EngineMode =
        if (introApplied) stored else EngineMode.UAC_DIRECT
}
