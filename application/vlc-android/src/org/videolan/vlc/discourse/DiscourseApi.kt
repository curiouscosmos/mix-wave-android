package org.videolan.vlc.discourse

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.Cache
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.videolan.resources.AppContextProvider
import org.videolan.resources.util.ConnectivityInterceptor
import org.videolan.vlc.BuildConfig
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.PUT
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

interface DiscourseApi {
    @DELETE("likes")
    suspend fun unlike(
        @Query("user_id") userId: String,
        @Query("discourse_id") discourseId: String? = null,
        @Query("discourse_audio_id") audioId: String? = null
    ): UnlikeResponse

    @GET("likes")
    suspend fun likes(
        @Query("user_id") userId: String,
        @Query("_t") cacheBuster: Long = System.currentTimeMillis(),
        @Header("Cache-Control") cacheControl: String = "no-cache, no-store"
    ): UserLikesResponse

    @GET(".")
    suspend fun index(@Header("Cache-Control") cacheControl: String? = null): ApiIndex

    @GET("discourses")
    suspend fun discourses(
        @Query("page") page: Int = 1,
        @Query("search") search: String? = null,
        @Query("is_audio_cleaned") isAudioCleaned: Boolean? = null,
        @Query("language") language: String? = null,
        @Query("sort") sort: String? = null,
        @Header("Cache-Control") cacheControl: String? = null
    ): PageResponse<Discourse>

    @GET("discourse-categories")
    suspend fun discourseCategories(
        @Header("Cache-Control") cacheControl: String? = null
    ): DiscourseCategoriesResponse

    @GET("discourses/category/{category_id}")
    suspend fun discoursesByCategory(
        @Path("category_id") categoryId: String,
        @Query("page") page: Int,
        @Header("Cache-Control") cacheControl: String? = null
    ): PageResponse<Discourse>

    @GET("discourse-audios")
    suspend fun discourseAudios(
        @Query("page") page: Int = 1,
        @Query("search") search: String? = null,
        @Query("discourse_name") discourseName: String? = null,
        @Query("language") language: String? = null,
        @Header("Cache-Control") cacheControl: String? = null
    ): PageResponse<DiscourseAudio>

    @GET("discourse-audios")
    suspend fun discourseAudios(
        @Query("discourse_id") discourseId: String,
        @Header("Cache-Control") cacheControl: String? = null
    ): DiscourseAudiosResponse

    @PUT("discourses/{id}/like")
    suspend fun likeDiscourse(@Path("id") id: String, @Body body: LikeRequest): LikeResponse

    @PUT("discourse-audios/{id}/like")
    suspend fun likeDiscourseAudio(@Path("id") id: String, @Body body: LikeRequest): LikeResponse

    @PUT("switch/{audio_track_id}/{user_id}")
    suspend fun recordOriginalSwitch(
        @Path("audio_track_id") audioTrackId: String,
        @Path("user_id") userId: String
    ): retrofit2.Response<ResponseBody>

    @POST("stats")
    suspend fun recordStats(@Body body: StatsRequest): StatsResponse

    @GET("stats")
    suspend fun discourseStats(
        @Query("by") by: String = "discourse",
        @Query("time") time: String = "7_days",
        @Header("Cache-Control") cacheControl: String? = null
    ): DiscourseStatsResponse

    @GET("stats")
    suspend fun discourseAudioStats(
        @Query("by") by: String = "discourse_audio",
        @Query("time") time: String = "7_days",
        @Header("Cache-Control") cacheControl: String? = null
    ): DiscourseAudioStatsResponse
}

object DiscourseApiClient {
    val instance: DiscourseApi by lazy {
        Retrofit.Builder()
            .baseUrl(BuildConfig.OSHO_API_URL)
            .client(
                OkHttpClient.Builder()
                    .cache(Cache(File(AppContextProvider.appContext.cacheDir, "osho-api"), 10L * 1024 * 1024))
                    .addInterceptor { chain ->
                        chain.proceed(
                            chain.request().newBuilder()
                                .header("x-api-key", BuildConfig.OSHO_API_KEY)
                                .build()
                        )
                    }
                    .addInterceptor(StaleCacheInterceptor())
                    .addNetworkInterceptor(ConnectivityInterceptor(AppContextProvider.appContext))
                    .addNetworkInterceptor(CacheResponseInterceptor())
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .build()
            )
            .addConverterFactory(
                MoshiConverterFactory.create(Moshi.Builder().add(KotlinJsonAdapterFactory()).build())
            )
            .build()
            .create(DiscourseApi::class.java)
    }
}

internal class CacheResponseInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = chain.proceed(chain.request()).let { response ->
        if (response.request.url.pathSegments.lastOrNull() == "likes")
            response.newBuilder().header("Cache-Control", "no-store").build()
        else if (response.request.method == "GET" && response.isSuccessful && !response.cacheControl.noStore)
            response.newBuilder().header("Cache-Control", "public, max-age=0").build()
        else response
    }
}

internal class StaleCacheInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method != "GET" || request.url.pathSegments.lastOrNull() == "likes" || request.cacheControl.onlyIfCached) {
            return chain.proceed(request)
        }
        val response = try {
            chain.proceed(request)
        } catch (error: IOException) {
            return cached(chain, request) ?: throw error
        }
        if (response.code < 500) return response
        // Release the network exchange before asking OkHttp for a cached response.
        val body = response.body
        val errorResponse = response.newBuilder().body(body?.use {
            ResponseBody.create(it.contentType(), it.bytes())
        }).build()
        return cached(chain, request) ?: errorResponse
    }

    private fun cached(chain: Interceptor.Chain, request: Request): Response? {
        val response = chain.proceed(
            request.newBuilder().header("Cache-Control", CACHE_ONLY).build()
        )
        return if (response.code == 504) null.also { response.close() } else response
    }
}

private const val MAX_STALE_SECONDS = Int.MAX_VALUE
internal const val CACHE_ONLY = "only-if-cached, max-stale=$MAX_STALE_SECONDS"
internal const val FORCE_REFRESH = "no-cache"
internal fun cacheControl(forceRefresh: Boolean) = if (forceRefresh) FORCE_REFRESH else null
