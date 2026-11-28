package com.uacspoofer.mobile.ui

import com.uacspoofer.mobile.engine.foxy.FoxyPhase

internal object FoxyStatusCopy {
    fun stage(phase: FoxyPhase, persian: Boolean): String? {
        if (!persian) return null
        return when (phase) {
            FoxyPhase.STARTING -> "آماده‌سازی موتور فایرفاکس"
            FoxyPhase.AUTH -> "ورود به حساب فایرفاکس"
            FoxyPhase.EDGE -> "پیدا کردن نزدیک‌ترین سرور فایرفاکس"
            FoxyPhase.TUNNEL -> "ساخت تونل و رلهٔ محلی"
            FoxyPhase.CONNECTED -> "به فایرفاکس VPN وصل شدی"
            FoxyPhase.IDLE, FoxyPhase.FAILED -> null
        }
    }
}
