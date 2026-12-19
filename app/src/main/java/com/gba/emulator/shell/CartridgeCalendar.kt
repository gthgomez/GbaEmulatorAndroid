package com.gba.emulator.shell

import java.time.LocalDateTime

/** S-3511A civil time in binary. Sunday is 0. Never wrap an unsupported year. */
internal fun cartridgeCalendar(now: LocalDateTime): ByteArray? {
    if (now.year !in 2000..2099) return null
    return byteArrayOf(
        (now.year - 2000).toByte(), now.monthValue.toByte(), now.dayOfMonth.toByte(),
        (now.dayOfWeek.value % 7).toByte(), now.hour.toByte(), now.minute.toByte(), now.second.toByte(),
    )
}
