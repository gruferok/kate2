package com.katplus.app.data.remote.model

import com.google.gson.annotations.SerializedName

data class TrackObject(
    @SerializedName("id") val id: String?,
    @SerializedName("title") val title: String?,
    @SerializedName("artist") val artist: String?,
    @SerializedName("duration") val duration: Long?,
    @SerializedName("cover_url") val coverUrl: String?,
    @SerializedName("stream_url") val streamUrl: String?,
    // Local-only: absolute path to a user-set cover (EMO/_covers/<id>.jpg).
    // Never populated from VK JSON; carried so the UI can prefer it over
    // coverUrl and offer a "reset cover" action when present.
    val customCoverPath: String? = null
)

data class SearchResponse(
    @SerializedName("tracks") val tracks: List<TrackObject>
)
