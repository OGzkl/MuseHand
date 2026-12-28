// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core

import kotlin.test.Test
import kotlin.test.assertEquals

class GadgetIdentityTest {
    @Test
    fun museListsThePhoneUnderTheAndroidName() {
        assertEquals("MuseHand Android", GadgetIdentity.DISPLAY_NAME)
    }
}
