package com.smanga.browser

import android.app.Application
import android.util.Log
import com.smanga.browser.adblock.AdBlockerEngine
import com.smanga.browser.data.AppPreferences
import org.opencv.android.OpenCVLoader

class SMangaApp : Application() {

    lateinit var prefs: AppPreferences
        private set

    lateinit var adBlocker: AdBlockerEngine
        private set

    var openCvReady: Boolean = false
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = AppPreferences(this)
        adBlocker = AdBlockerEngine(this, prefs)

        openCvReady = try {
            val loaded = OpenCVLoader.initLocal()
            Log.i("SMangaApp", "OpenCV 4.10 initLocal = $loaded")
            loaded
        } catch (t: Throwable) {
            Log.e("SMangaApp", "OpenCV init failed: ${t.message}", t)
            false
        }
    }

    companion object {
        lateinit var instance: SMangaApp
            private set
    }
}
