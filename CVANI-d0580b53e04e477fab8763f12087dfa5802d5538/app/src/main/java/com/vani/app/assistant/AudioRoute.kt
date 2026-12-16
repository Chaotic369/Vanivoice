package com.vani.app.assistant

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/** With headphones the mic cannot hear Vani's voice, so it may stay open while Vani talks. */
object AudioRoute {
    private val PRIVATE_OUTPUTS = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        22 /* USB headset */, 23 /* hearing aid */, 26 /* BLE headset */,
    )

    fun headphones(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in PRIVATE_OUTPUTS }
    }.getOrDefault(false)
}
