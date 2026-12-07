package org.videolan.vlc.discourse

import com.squareup.moshi.Json
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

data class PaginationMeta(
    val page: Int,
    @Json(name = "page_size") val pageSize: Int,
    @Json(name = "total_records") val totalRecords: Int,
    @Json(name = "total_pages") val totalPages: Int
)

@Parcelize
data class Discourse(
    val id: String,
    val title: String,
    @Json(name = "thumbnail_url") val thumbnailUrl: String?,
    @Json(name = "is_audio_cleaned") val isAudioCleaned: Boolean,
    val language: String,
    val slug: String?,
    @Json(name = "created_at") val createdAt: String,
    @Json(name = "updated_at") val updatedAt: String,
    @Json(name = "total_tracks") val totalTracks: Int = 0,
    @Json(name = "total_likes") val totalLikes: Int = 0,
    val plays: Int = 0,
    @Json(name = "location") val location: String? = null,
    @Json(name = "date") val date: String? = null
) : Parcelable

data class DiscourseAudio(
    val id: String,
    @Json(name = "discourse_id") val discourseId: String,
    @Json(name = "discourse_name") val discourseName: String,
    @Json(name = "discourse_thumbnail_url") val discourseThumbnailUrl: String?,
    val language: String,
    val title: String,
    @Json(name = "audio_url") val audioUrl: String,
    @Json(name = "audio_url_original") val audioUrlOriginal: String? = null,
    @Json(name = "duration_seconds") val durationSeconds: Double?,
    @Json(name = "file_size") val fileSize: Long?,
    @Json(name = "mime_type") val mimeType: String?,
    @Json(name = "track_number") val trackNumber: Int?,
    @Json(name = "created_at") val createdAt: String,
    @Json(name = "updated_at") val updatedAt: String,
    @Json(name = "total_likes") val totalLikes: Int = 0,
    val plays: Int = 0,
    @Json(name = "has_cc") val hasCc: Boolean? = false,
    @Json(name = "cc_path") val ccPath: String? = null
)

val DiscourseAudio.hasOriginalAudio: Boolean
    get() = !audioUrlOriginal.isNullOrBlank() && resolveDiscourseUrl(audioUrlOriginal) != null

fun DiscourseAudio.activeAudioUrl(useOriginal: Boolean): String =
    if (useOriginal && hasOriginalAudio) audioUrlOriginal!! else audioUrl

data class PageResponse<T>(val data: List<T>, val meta: PaginationMeta)

data class DiscourseCategory(
    val id: String,
    val label: String,
    @Json(name = "thumbnail") val thumbnailUrl: String?
)

data class DiscourseCategoriesResponse(val data: List<DiscourseCategory>)

data class DiscourseAudiosResponse(
    val data: List<DiscourseAudio>,
    val meta: TotalRecordsMeta
)

data class TotalRecordsMeta(@Json(name = "total_records") val totalRecords: Int)

data class ApiIndex(val message: String, val endpoints: Map<String, String>)

data class LikeRequest(@Json(name = "user_id") val userId: String)

data class UserLikesResponse(
    @Json(name = "discourse") val discourseIds: Set<String>,
    @Json(name = "discourse_audio") val audioIds: Set<String>
)

data class StatsRequest(
    @Json(name = "user_id") val userId: String,
    @Json(name = "discourse_id") val discourseId: String,
    @Json(name = "discourse_audio_id") val discourseAudioId: String
)

data class StatsResponse(val data: StatsData)

data class ListeningStatsMeta(val by: String, val time: String, val limit: Int)

data class DiscourseStatsResponse(val data: List<Discourse>, val meta: ListeningStatsMeta)

data class DiscourseAudioStatsResponse(val data: List<DiscourseAudio>, val meta: ListeningStatsMeta)

data class StatsData(
    val recorded: Boolean,
    val reason: String? = null
)

data class LikeResponse(val data: LikeData)

data class UnlikeResponse(val data: UnlikeData)

data class UnlikeData(
    @Json(name = "discourse_id") val discourseId: String? = null,
    @Json(name = "discourse_audio_id") val discourseAudioId: String? = null,
    @Json(name = "liked_by_user_id") val likedByUserId: String,
    val unliked: Boolean,
    @Json(name = "total_likes") val totalLikes: Int
)

data class LikeData(
    @Json(name = "discourse_id") val discourseId: String? = null,
    @Json(name = "discourse_audio_id") val discourseAudioId: String? = null,
    @Json(name = "liked_by_user_id") val likedByUserId: String,
    val liked: Boolean,
    @Json(name = "total_likes") val totalLikes: Int
)
