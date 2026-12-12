package com.midrive.gallery

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.midrive.gallery.di.AppContainer
import com.midrive.gallery.domain.AppContainerApi

class MiDriveGalleryApp : Application(), ImageLoaderFactory {

    private val appContainer: AppContainer by lazy { AppContainer(this) }

    val container: AppContainerApi
        get() = appContainer

    internal fun requireAppContainer(): AppContainer = appContainer

    override fun newImageLoader(): ImageLoader = container.imageLoader
}
