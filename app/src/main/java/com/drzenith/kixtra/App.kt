package com.drzenith.kixtra

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.drzenith.kixtra.data.Store
import com.drzenith.kixtra.net.Http
import com.drzenith.kixtra.player.PlayerController

class App : Application(), SingletonImageLoader.Factory {
    lateinit var store: Store
        private set
    lateinit var playerController: PlayerController
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = Store(this)
        playerController = PlayerController(this, store)
    }

    /** Images share the app's HTTP client (one connection pool and thread pool). */
    override fun newImageLoader(context: Context): ImageLoader =
        ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { Http.client })) }
            .build()

    companion object {
        lateinit var instance: App
            private set
    }
}
