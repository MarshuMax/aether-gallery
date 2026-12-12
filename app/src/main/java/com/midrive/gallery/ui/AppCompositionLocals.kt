package com.midrive.gallery.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.midrive.gallery.domain.AppContainerApi

val LocalAppContainer = staticCompositionLocalOf<AppContainerApi> {
    error("AppContainerApi not provided in CompositionLocal")
}
