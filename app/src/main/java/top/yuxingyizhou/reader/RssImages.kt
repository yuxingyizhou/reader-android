package top.yuxingyizhou.reader

import android.content.Context
import coil.ImageLoader
import coil.decode.SvgDecoder
import coil.disk.DiskCache
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

internal object RssImages {
    @Volatile private var shared: ImageLoader? = null

    fun loader(context: Context): ImageLoader = shared ?: synchronized(this) {
        shared ?: create(context.applicationContext).also { shared=it }
    }

    private fun create(context: Context): ImageLoader {
        val transport=OkHttpClient.Builder().followSslRedirects(false)
            .connectTimeout(12,TimeUnit.SECONDS).readTimeout(30,TimeUnit.SECONDS)
            .callTimeout(45,TimeUnit.SECONDS)
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("User-Agent","Mozilla/5.0 (Android) Reader/0.8").build())
            }.build()
        return ImageLoader.Builder(context)
            .okHttpClient(transport)
            .components { add(SvgDecoder.Factory()) }
            .diskCache {
                DiskCache.Builder().directory(context.cacheDir.resolve("rss-images"))
                    .maxSizeBytes(128L*1024*1024).build()
            }
            .respectCacheHeaders(false)
            .build()
    }
}
