package xyz.mdhv.asom.wear

import android.app.Application

class WearApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        WearServiceLocator.init(this)
        // Every process start, including the one WorkManager creates only to finish a queued download.
        WearServiceLocator.installDownloadLedgerSink()
    }
}
