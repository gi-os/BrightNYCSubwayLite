package com.gios.brightnycsubwaylite

import android.view.KeyEvent
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.gios.brightnycsubwaylite.data.Cities
import com.gios.brightnycsubwaylite.data.City
import com.gios.brightnycsubwaylite.hw.WheelBus
import com.gios.brightnycsubwaylite.hw.dispatch
import com.gios.brightnycsubwaylite.ui.Note
import com.gios.brightnycsubwaylite.ui.Page
import com.gios.brightnycsubwaylite.ui.SettingRow
import com.gios.brightnycsubwaylite.ui.SubwayScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen

/**
 * The tool's settings, from Home. For now one: which city. A city picked there is handed
 * on to Home as this screen's result, and Home starts over for it. Backing out hands on
 * nothing.
 */
class SettingsScreen(sealedActivity: SealedLightActivity) : SimpleLightScreen<City>(sealedActivity) {

    private val wheel = WheelBus()
    private val page = Page()

    override fun onKeyDown(keyCode: Int, event: KeyEvent) =
        wheel.dispatch(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent) =
        wheel.dispatch(event) || super.onKeyUp(keyCode, event)

    @Composable
    override fun Content() {
        val city = Cities.current
        val version = toolManifest().versionName
        SubwayScreen(
            title = "Settings",
            wheel = wheel,
            page = page,
            onBack = { goBack() },
            bottom = emptyList(),
            // The page stays put, so the version stays at its foot.
            still = true,
        ) {
            SettingRow("City", "${city.place} · ${city.system}") {
                navigateTo<City>({ CityScreen(it, first = false) }) { picked -> goBack(picked) }
            }
            Spacer(Modifier.weight(1f))
            if (version != null) Note(version, Modifier.fillMaxWidth())
        }
    }
}
