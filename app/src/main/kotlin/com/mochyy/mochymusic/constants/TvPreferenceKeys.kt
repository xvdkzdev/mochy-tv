// TvPreferenceKeys.kt

package com.mochyy.mochymusic.constants

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey

// settings that only make sense on the big screen; the phone's pages never show these,
// and the tv's settings page never shows the touch-only ones
val TvShowVideoBackgroundsKey = booleanPreferencesKey("tvShowVideoBackgrounds")
val TvReduceMotionKey = booleanPreferencesKey("tvReduceMotion")
val TvBackRowsFirstKey = booleanPreferencesKey("tvBackRowsFirst")
val TvAutoPlayOnLaunchKey = booleanPreferencesKey("tvAutoPlayOnLaunch")
val TvLoginMethodKey = stringPreferencesKey("tvLoginMethod")

// what the tv's own account page offers: nothing but the guest profile until someone signs in
enum class TvLoginMethod {
    GUEST,
    PAIR,
    REMOTE,
}
