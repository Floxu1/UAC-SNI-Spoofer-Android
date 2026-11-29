package com.uacspoofer.mobile.engine.foxy

object FoxyRuntime {
    @Volatile
    var socksPort: Int = 0

    @Volatile
    var httpPort: Int = 0

    val hasListener: Boolean get() = socksPort > 0
}
