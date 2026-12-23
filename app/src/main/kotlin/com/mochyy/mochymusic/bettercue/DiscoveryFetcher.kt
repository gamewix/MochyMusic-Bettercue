package com.mochyy.mochymusic.bettercue

import android.content.Context
import com.mochyy.mochymusic.BuildConfig
import com.mochyy.mochymusic.backend.CatalogBackend
import com.mochyy.mochymusic.db.DatabaseDao
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.db.entities.Song
import com.mochyy.mochymusic.extensions.toMediaItem
import com.mochyy.mochymusic.models.MediaMetadata
import com.mochyy.mochymusic.module.catalog.SearchFilter
import com.mochyy.mochymusic.module.catalog.SongItem
import com.mochyy.mochymusic.module.catalog.WatchEndpoint
import com.mochyy.mochymusic.utils.OfflineMode
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.http.userAgent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reuses Mochy's existing local database, active catalog backend (InnerTube/BYOS pack),
 * and optional Last.fm / Libre.fm similar-artist lookups (no mandatory API keys) to fetch
 * candidate tracks and classify them into Comfort, Deepening, and pure Discovery tiers.
 */
@Singleton
class DiscoveryFetcher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: MusicDatabase,
) {
    private val httpClient by lazy {
        HttpClient(OkHttp) {
            install(HttpTimeout) {
                connectTimeoutMillis = 3_000
                requestTimeoutMillis = 3_500
                socketTimeoutMillis = 3_500
            }
            expectSuccess = false
        }
    }

    suspend fun fetchCandidates(
        seed: MediaMetadata?,
        profile: AffinityEngine.AffinityProfile,
        heardSongIds: Set<String>,
    ): List<DiscoveryCandidate> = withContext(Dispatchers.IO) {
        val topArtistKeys = profile.topArtistKeys(MAX_TOP_ARTISTS)
        val topGenres = profile.topGenres(MAX_TOP_GENRES)
        val canUseOnline = !OfflineMode.isOn && CatalogBackend.isAvailable.value

        val collected = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            coroutineScope {
                val localJob = async { fetchLocalPool(topArtistKeys, profile, heardSongIds) }
                val deepeningJob = async {
                    if (canUseOnline) fetchDeepeningPool(topArtistKeys, profile, heardSongIds) else emptyList()
                }
                val radioJob = async {
                    if (canUseOnline) fetchSeedRadioAndRelated(seed, profile, heardSongIds) else emptyList()
                }
                val genreJob = async {
                    if (canUseOnline) fetchGenreDiscovery(topGenres, profile, heardSongIds) else emptyList()
                }
                val similarJob = async {
                    if (canUseOnline) fetchOptionalSimilarArtists(topArtistKeys, profile, heardSongIds) else emptyList()
                }
                buildList {
                    addAll(localJob.await())
                    addAll(deepeningJob.await())
                    addAll(radioJob.await())
                    addAll(genreJob.await())
                    addAll(similarJob.await())
                }
            }
        }.orEmpty()

        // If online timed out, still guarantee local candidates are returned cleanly.
        val sourceList = collected.ifEmpty {
            runCatching { fetchLocalPool(topArtistKeys, profile, heardSongIds) }.getOrDefault(emptyList())
        }

        deduplicateCandidates(sourceList, seed?.id)
    }

    private suspend fun fetchLocalPool(
        topArtistKeys: List<String>,
        profile: AffinityEngine.AffinityProfile,
        heardSongIds: Set<String>,
    ): List<DiscoveryCandidate> {
        val dao: DatabaseDao = database
        val result = ArrayList<DiscoveryCandidate>()

        for (key in topArtistKeys) {
            val artistId = profile.artistIdByKey[key] ?: continue
            val songs = runCatching { dao.artistSongsByPlayTimeAsc(artistId).first().take(12) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrDefault(emptyList())
            songs.forEach { song ->
                result += song.toCandidate(profile, heardSongIds, baseQuality = 1.15)
            }
        }

        val quickPicks = runCatching { dao.quickPicks().first().take(24) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
        quickPicks.forEach { song ->
            result += song.toCandidate(profile, heardSongIds, baseQuality = 1.05)
        }

        val liked = runCatching { dao.likedSongsByRowIdAsc().first().shuffled().take(24) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
        liked.forEach { song ->
            result += song.toCandidate(profile, heardSongIds, baseQuality = 1.25)
        }

        return result
    }

    private suspend fun fetchDeepeningPool(
        topArtistKeys: List<String>,
        profile: AffinityEngine.AffinityProfile,
        heardSongIds: Set<String>,
    ): List<DiscoveryCandidate> {
        val result = ArrayList<DiscoveryCandidate>()
        for (key in topArtistKeys.take(2)) {
            val artistId = profile.artistIdByKey[key]
            val artistName = profile.artistNameByKey[key]
            val songs: List<SongItem> = when {
                !artistId.isNullOrBlank() -> runCatching {
                    CatalogBackend.artist(artistId).getOrNull()?.sections.orEmpty()
                        .flatMap { it.items }
                        .filterIsInstance<SongItem>()
                        .take(15)
                }.onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(emptyList())

                !artistName.isNullOrBlank() -> runCatching {
                    CatalogBackend.search(artistName, SearchFilter.FILTER_SONG).getOrNull()?.items.orEmpty()
                        .filterIsInstance<SongItem>()
                        .filter { item ->
                            item.artists.any { it.name.equals(artistName, ignoreCase = true) }
                        }
                        .take(12)
                }.onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(emptyList())

                else -> emptyList()
            }
            songs.forEach { song ->
                result += song.toCandidate(profile, heardSongIds, baseQuality = 1.05)
            }
        }
        return result
    }

    private suspend fun fetchSeedRadioAndRelated(
        seed: MediaMetadata?,
        profile: AffinityEngine.AffinityProfile,
        heardSongIds: Set<String>,
    ): List<DiscoveryCandidate> {
        val seedId = seed?.id?.takeIf { it.isNotBlank() && !it.startsWith("LOCAL_") } ?: return emptyList()
        val result = ArrayList<DiscoveryCandidate>()

        val nextRes = runCatching {
            CatalogBackend.next(WatchEndpoint(videoId = seedId, playlistId = "RDAMVM$seedId")).getOrNull()
        }.onFailure { if (it is CancellationException) throw it }
            .getOrNull()

        nextRes?.items.orEmpty().forEach { song ->
            result += song.toCandidate(profile, heardSongIds, baseQuality = 1.10)
        }

        val relatedEndpoint = nextRes?.relatedEndpoint ?: runCatching {
            CatalogBackend.next(WatchEndpoint(videoId = seedId)).getOrNull()?.relatedEndpoint
        }.getOrNull()

        if (relatedEndpoint != null) {
            val relatedSongs = runCatching {
                CatalogBackend.related(relatedEndpoint).getOrNull()?.songs.orEmpty()
            }.onFailure { if (it is CancellationException) throw it }
                .getOrDefault(emptyList())
            relatedSongs.forEach { song ->
                result += song.toCandidate(profile, heardSongIds, baseQuality = 1.0)
            }
        }

        return result
    }

    private suspend fun fetchGenreDiscovery(
        topGenres: List<String>,
        profile: AffinityEngine.AffinityProfile,
        heardSongIds: Set<String>,
    ): List<DiscoveryCandidate> {
        val result = ArrayList<DiscoveryCandidate>()
        for (genre in topGenres) {
            val songs = runCatching {
                CatalogBackend.search(genre, SearchFilter.FILTER_SONG).getOrNull()?.items.orEmpty()
                    .filterIsInstance<SongItem>()
                    .take(12)
            }.onFailure { if (it is CancellationException) throw it }
                .getOrDefault(emptyList())

            songs.forEach { song ->
                result += song.toCandidate(
                    profile = profile,
                    heardSongIds = heardSongIds,
                    extraGenres = listOf(genre),
                    baseQuality = 0.95,
                )
            }
        }
        return result
    }

    /**
     * Optional enrichment using Last.fm or Libre.fm `artist.getSimilar` only when a key is
     * already present in BuildConfig (never required; fails silently with zero external trackers).
     */
    private suspend fun fetchOptionalSimilarArtists(
        topArtistKeys: List<String>,
        profile: AffinityEngine.AffinityProfile,
        heardSongIds: Set<String>,
    ): List<DiscoveryCandidate> {
        val primaryKey = topArtistKeys.firstOrNull() ?: return emptyList()
        val artistName = profile.artistNameByKey[primaryKey]?.takeIf { it.isNotBlank() } ?: return emptyList()

        val (apiRoot, apiKey) = when {
            BuildConfig.LASTFM_API_KEY.isNotBlank() ->
                "https://ws.audioscrobbler.com/2.0/" to BuildConfig.LASTFM_API_KEY
            BuildConfig.LIBREFM_API_KEY.isNotBlank() ->
                "https://libre.fm/2.0/" to BuildConfig.LIBREFM_API_KEY
            else -> return emptyList()
        }

        val similarNames = runCatching {
            val response = httpClient.get(apiRoot) {
                userAgent("Mochy/${BuildConfig.VERSION_NAME}")
                parameter("method", "artist.getSimilar")
                parameter("artist", artistName)
                parameter("api_key", apiKey)
                parameter("limit", "5")
                parameter("format", "json")
            }
            if (!response.status.isSuccess()) return@runCatching emptyList()
            val root = Json.parseToJsonElement(response.bodyAsText()) as? JsonObject ?: return@runCatching emptyList()
            val similarArtists = (root["similarartists"] as? JsonObject)?.get("artist") as? JsonArray
                ?: return@runCatching emptyList()
            similarArtists.mapNotNull { el ->
                ((el as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
        }.onFailure {
            if (it is CancellationException) throw it
            Timber.tag(TAG).d(it, "Optional similar-artist lookup skipped for %s", artistName)
        }.getOrDefault(emptyList())

        val unheardSimilar = similarNames
            .filter { name -> "name:${name.lowercase()}" !in profile.heardArtistKeys }
            .take(2)

        val result = ArrayList<DiscoveryCandidate>()
        for (name in unheardSimilar) {
            val songs = runCatching {
                CatalogBackend.search(name, SearchFilter.FILTER_SONG).getOrNull()?.items.orEmpty()
                    .filterIsInstance<SongItem>()
                    .take(6)
            }.onFailure { if (it is CancellationException) throw it }
                .getOrDefault(emptyList())
            songs.forEach { song ->
                result += song.toCandidate(profile, heardSongIds, baseQuality = 1.05)
            }
        }
        return result
    }

    private fun Song.toCandidate(
        profile: AffinityEngine.AffinityProfile,
        heardSongIds: Set<String>,
        baseQuality: Double,
    ): DiscoveryCandidate {
        val artistKeys = artists.map { normalizeArtistKey(it.id, it.name) }.filter { it.isNotEmpty() }
        val genres = listOfNotNull(normalizeGenre(song.genre))
        val tier = classifyTier(
            songId = song.id,
            artistKeys = artistKeys,
            heardSongIds = heardSongIds,
            heardArtistKeys = profile.heardArtistKeys,
            defaultIfLocalUnheard = CandidateTier.COMFORT,
        )
        return DiscoveryCandidate(
            mediaItem = toMediaItem(),
            songId = song.id,
            artistKeys = artistKeys,
            genres = genres,
            tier = tier,
            baseQuality = baseQuality,
        )
    }

    private fun SongItem.toCandidate(
        profile: AffinityEngine.AffinityProfile,
        heardSongIds: Set<String>,
        extraGenres: List<String> = emptyList(),
        baseQuality: Double,
    ): DiscoveryCandidate {
        val artistKeys = artists.map { normalizeArtistKey(it.id, it.name) }.filter { it.isNotEmpty() }
        val tier = classifyTier(
            songId = id,
            artistKeys = artistKeys,
            heardSongIds = heardSongIds,
            heardArtistKeys = profile.heardArtistKeys,
            defaultIfLocalUnheard = CandidateTier.DISCOVERY,
        )
        return DiscoveryCandidate(
            mediaItem = toMediaItem(),
            songId = id,
            artistKeys = artistKeys,
            genres = extraGenres,
            tier = tier,
            baseQuality = baseQuality,
        )
    }

    private fun classifyTier(
        songId: String,
        artistKeys: List<String>,
        heardSongIds: Set<String>,
        heardArtistKeys: Set<String>,
        defaultIfLocalUnheard: CandidateTier,
    ): CandidateTier = when {
        songId in heardSongIds -> CandidateTier.COMFORT
        artistKeys.any { it in heardArtistKeys } -> CandidateTier.DEEPENING
        else -> defaultIfLocalUnheard
    }

    private fun deduplicateCandidates(
        candidates: List<DiscoveryCandidate>,
        seedId: String?,
    ): List<DiscoveryCandidate> {
        val byId = LinkedHashMap<String, DiscoveryCandidate>(candidates.size)
        for (candidate in candidates) {
            if (candidate.songId.isBlank() || candidate.songId == seedId) continue
            val existing = byId[candidate.songId]
            if (existing == null || candidate.genres.size > existing.genres.size || candidate.baseQuality > existing.baseQuality) {
                byId[candidate.songId] = candidate
            }
        }
        return byId.values.toList()
    }

    companion object {
        private const val TAG = "BetterCueDiscovery"
        private const val MAX_TOP_ARTISTS = 3
        private const val MAX_TOP_GENRES = 2
        private const val FETCH_TIMEOUT_MS = 8_000L
    }
}
