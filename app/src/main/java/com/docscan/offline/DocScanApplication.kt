package com.docscan.offline

import android.app.Application
import android.util.Log
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import org.opencv.android.OpenCVLoader

class DocScanApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        isOpenCvReady = OpenCVLoader.initLocal()
        if (!isOpenCvReady) {
            Log.e(TAG, "OpenCV initialization failed")
        }
        PDFBoxResourceLoader.init(applicationContext)
    }

    companion object {
        private const val TAG = "DocScanApplication"

        @Volatile
        var isOpenCvReady: Boolean = false
            private set
    }
}
