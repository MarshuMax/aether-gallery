package com.midrive.gallery.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import com.midrive.gallery.MiDriveGalleryApp
import com.midrive.gallery.ui.navigation.AppNavGraph
import com.midrive.gallery.ui.theme.MiDriveGalleryTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val container = (application as MiDriveGalleryApp).container

        setContent {
            CompositionLocalProvider(LocalAppContainer provides container) {
                MiDriveGalleryTheme {
                    AppNavGraph()
                }
            }
        }
    }
}
