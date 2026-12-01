package com.bromide.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.bromide.engine.Lut
import com.bromide.engine.Stock
import java.util.LinkedHashMap

class BromideApp : Application() {
    lateinit var settings: Settings
        private set

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        Roll.init(this)
        Billing.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_service), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.channel_service_desc)
            }
        )
        // Film cards show sooner: the grain is built before the first one needs it.
        Thread({ Previews.warmUp(this) }, "bromide-warmup").apply { priority = Thread.MIN_PRIORITY }.start()
        nm.createNotificationChannel(
            NotificationChannel(PHONE_CHANNEL_ID, getString(R.string.channel_phone), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.channel_phone_desc)
            }
        )
    }

    companion object {
        const val CHANNEL_ID = "bromide_service"
        const val PHONE_CHANNEL_ID = "bromide_phone"
    }
}

/** Loads baked film LUTs from the app's assets, keeping the last few in memory (about 3 MB each). */
object LutStore {
    private val cache = object : LinkedHashMap<String, Lut>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Lut>?): Boolean = size > 8
    }
    /** One lock per film: film cards load different films at the same time. */
    private val locks = HashMap<String, Any>()

    fun get(context: Context, stock: Stock): Lut {
        synchronized(cache) { cache[stock.lut]?.let { return it } }
        val lock = synchronized(locks) { locks.getOrPut(stock.lut) { Any() } }
        synchronized(lock) {
            synchronized(cache) { cache[stock.lut]?.let { return it } }
            val lut = context.assets.open("luts/${stock.lut}.lut").buffered(1 shl 16).use { Lut.read(it) }
            synchronized(cache) { cache[stock.lut] = lut }
            return lut
        }
    }
}
