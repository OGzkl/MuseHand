// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import gg.ogzkl.musehand.avatar.MuseAvatar
import gg.ogzkl.musehand.avatar.MuseLook
import gg.ogzkl.musehand.avatar.MuseMode
import gg.ogzkl.musehand.avatar.museAccent
import gg.ogzkl.musehand.ui.theme.DisplayPanel
import gg.ogzkl.musehand.ui.theme.DisplayStrip
import gg.ogzkl.musehand.ui.theme.Key
import gg.ogzkl.musehand.ui.theme.Lamp
import gg.ogzkl.musehand.ui.theme.Module
import gg.ogzkl.musehand.ui.theme.MuseType
import gg.ogzkl.musehand.ui.theme.NumberChip
import gg.ogzkl.musehand.ui.theme.SectionHeading
import gg.ogzkl.musehand.ui.theme.Signal
import gg.ogzkl.musehand.ui.theme.Space
import gg.ogzkl.musehand.ui.theme.StatusRow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The parts on one page, light and dark, to judge the look before the screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = Shots.PHONE)
class ThemeShots {
    @get:Rule val compose = createComposeRule()

    @Test fun partsLight() = compose.shoot("theme_parts_light") { Parts() }

    @Config(qualifiers = "+night")
    @Test fun partsDark() = compose.shoot("theme_parts_dark") { Parts() }

    @Composable
    private fun Parts() {
        Column(Modifier.padding(Space.side), verticalArrangement = Arrangement.spacedBy(Space.l)) {
            val look = MuseLook(MuseMode.IDLE)
            DisplayPanel(Modifier.fillMaxWidth()) {
                MuseAvatar(look, Modifier.fillMaxWidth(0.62f).aspectRatio(1f).padding(top = Space.l))
                DisplayStrip(look, museAccent(look) ?: Signal.done, "muse", Modifier.padding(Space.l))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                Key("Details", {})
                Key("Talk", {}, fill = Signal.hero)
                Key("Stop", {}, fill = Signal.stop)
                Key("Off", {}, enabled = false)
            }
            SectionHeading("01", "Language")
            Module {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    NumberChip(3)
                    Text("accessibility", style = MuseType.mono)
                    Lamp(Signal.done, lit = true)
                    Lamp(Color.Unspecified, lit = false)
                }
                Text("Turn on MuseHand in Accessibility", style = MuseType.headline)
                StatusRow("Microphone", ok = true, value = "Allowed", onOff = "On")
                StatusRow("Pairing", ok = false, value = "Not yet", onOff = "Off", raw = "last problem: timeout")
            }
        }
    }
}
