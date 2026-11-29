/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */

package com.android.bluetooth.bthelper.utils.models

import com.android.bluetooth.bthelper.Constants.Icons

// Both charging-case variants use the same motion stream commands.
internal class AirPods5 : RegularPods() {
    override val modelNumbers = listOf("A3531", "A3532", "A3533", "A3439", "A3440", "A3441")
    override val model = "AirPods 5"
    override val manufacturer = Constants.MANUFACTURER_APPLE
    override val drawable: Int
        get() = Icons.AirPods_Gen4

    override val leftDrawable: Int
        get() = Icons.AirPods_Gen4_Left

    override val rightDrawable: Int
        get() = Icons.AirPods_Gen4_Right

    override val caseDrawable: Int
        get() = Icons.AirPods_Gen4_Case

    override val capabilities = setOf(
        Constants.Capability.LISTENING_MODE,
        Constants.Capability.ADAPTIVE_AUDIO,
        Constants.Capability.ADAPTIVE_VOLUME,
        Constants.Capability.CONVERSATION_AWARENESS,
        Constants.Capability.HEAD_GESTURES,
    )
}
