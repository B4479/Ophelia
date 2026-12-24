package io.dsh.localkb

import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException

/** 所有应用内 HTTP 请求共用一个开关，包括下载和重定向。 */
object AppNetwork {
    const val KEY = "offline_only"
    @Volatile private var blocked = true
    private val dispatcher = Dispatcher()
    private val guard = Interceptor { chain ->
        if (blocked) throw IOException("本地离线模式已开启")
        chain.proceed(chain.request())
    }

    fun client() = OkHttpClient.Builder().dispatcher(dispatcher)
        .addInterceptor(guard).addNetworkInterceptor(guard)

    fun offline(db: Db) = db.getSetting(KEY) == "1"

    @Synchronized
    fun refresh(db: Db) {
        blocked = offline(db)
        if (blocked) dispatcher.cancelAll()
    }

    @Synchronized
    fun setOffline(db: Db, value: Boolean) {
        if (value) {
            blocked = true
            dispatcher.cancelAll()
        }
        db.setSetting(KEY, if (value) "1" else "0")
        refresh(db)
    }
}
