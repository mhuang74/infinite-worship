package org.infiniteworship.android.model

/**
 * One curated Song Catalog row (web `CatalogSong` from `GET /api/catalog`).
 * [contentHash] is the SOW recording SHA-256 used as IW's import identity
 * (`imp_<content_hash>`); [hashPrefix] is its first 12 characters.
 */
data class CatalogSong(
    val songId: String,
    val title: String,
    val titlePinyin: String?,
    val composer: String?,
    val lyricist: String?,
    val albumName: String?,
    val musicalKey: String?,
    val contentHash: String,
    val hashPrefix: String,
    val tempoBpm: Double?,
    val durationSeconds: Double?,
    val importedAt: String?,
    val lyricsPreview: String?,
)

/** Shape of `GET /api/catalog` (web `CatalogResponse`). */
data class CatalogResponse(
    val enabled: Boolean,
    val songs: List<CatalogSong>,
)

/** Shape of `POST /api/catalog/import` (web `ImportResponse`). */
data class ImportResponse(
    val songId: String,
    val status: SongStatus,
)

/** Shape of a successful `DELETE /api/songs/{id}` response. */
data class DeleteResponse(
    val songId: String,
    val removed: Boolean,
)
