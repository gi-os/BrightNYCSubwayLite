package com.gios.brightnycsubwaylite

import android.view.KeyEvent
import androidx.compose.runtime.Composable
import com.gios.brightnycsubwaylite.data.Cities
import com.gios.brightnycsubwaylite.data.City
import com.gios.brightnycsubwaylite.hw.WheelBus
import com.gios.brightnycsubwaylite.hw.dispatch
import com.gios.brightnycsubwaylite.ui.CityRow
import com.gios.brightnycsubwaylite.ui.Page
import com.gios.brightnycsubwaylite.ui.SubwayScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen

/**
 * The cities there are, and a tap picks one, which is handed back to whoever opened this.
 *
 * With [first], at the first start, there is no arrow: a city has to be picked, and Home
 * leaves the tool if this is backed out of. Opened from Settings the arrow, and the phone's
 * own back, change nothing, and so does picking the city already chosen.
 */
class CityScreen(
    sealedActivity: SealedLightActivity,
    private val first: Boolean,
) : SimpleLightScreen<City>(sealedActivity) {

    private val wheel = WheelBus()
    private val page = Page()

    override fun onKeyDown(keyCode: Int, event: KeyEvent) =
        wheel.dispatch(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent) =
        wheel.dispatch(event) || super.onKeyUp(keyCode, event)

    @Composable
    override fun Content() {
        val current = Cities.current
        SubwayScreen(
            title = "Select city",
            wheel = wheel,
            page = page,
            onBack = if (first) null else ({ goBack() }),
            bottom = emptyList(),
        ) {
            Cities.all.forEach { city ->
                CityRow(city, chosen = !first && city.id == current.id) {
                    if (!first && city.id == current.id) goBack() else goBack(city)
                }
            }
        }
    }
}
