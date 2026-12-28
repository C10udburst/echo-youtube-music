package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.sandbox.SandboxInMemoryEchoStorage
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

// Header fragments captured live from WEB_REMIX browse on 2026-12-28 (album MPREb_HTJR3KB250X
// and channel UClYV6hHlupm_S_ObS1W-DYw), trimmed to the nodes the parsers read.
private const val ALBUM_HEADER_FIXTURE = """
{
  "contents": {
    "twoColumnBrowseResultsRenderer": {
      "tabs": [
        {
          "tabRenderer": {
            "content": {
              "sectionListRenderer": {
                "contents": [
                  {
                    "musicResponsiveHeaderRenderer": {
                      "title": { "runs": [ { "text": "Ljósíð Lifir" } ] },
                      "straplineTextOne": {
                        "runs": [
                          {
                            "text": "Anya Ranger",
                            "navigationEndpoint": {
                              "browseEndpoint": {
                                "browseId": "UCoKegSJQKubG3mTb5p4nOuQ",
                                "browseEndpointContextSupportedConfigs": {
                                  "browseEndpointContextMusicConfig": {
                                    "pageType": "MUSIC_PAGE_TYPE_ARTIST"
                                  }
                                }
                              }
                            }
                          }
                        ]
                      }
                    }
                  }
                ]
              }
            }
          }
        }
      ]
    }
  }
}
"""

private const val ARTIST_HEADER_FIXTURE = """
{
  "header": {
    "musicImmersiveHeaderRenderer": {
      "title": { "runs": [ { "text": "The Weeknd" } ] },
      "thumbnail": { "musicThumbnailRenderer": { "thumbnail": { "thumbnails": [
        { "url": "https://lh3.googleusercontent.com/banner=w540-h225", "width": 540, "height": 225 },
        { "url": "https://lh3.googleusercontent.com/banner=w1500-h625", "width": 1500, "height": 625 }
      ] } } }
    }
  }
}
"""

class YtmArtistCoverTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun albumHeaderArtistsCarryUcIdsWithoutCovers() {
        val album = parseAlbumHeader("MPREb_test", json.parseToJsonElement(ALBUM_HEADER_FIXTURE).jsonObject, "fb")
        val ar = album.artists.single()
        // Live album headers hand hydration UC channel ids and never a pre-set cover,
        // so the early-return skip and id-shape hypotheses cannot fire.
        assertEquals("UCoKegSJQKubG3mTb5p4nOuQ", ar.id)
        assertNull(ar.cover)
    }

    @Test
    fun immersiveHeaderThumbnailLiftsLargestUrl() {
        val root = json.parseToJsonElement(ARTIST_HEADER_FIXTURE).jsonObject
        val header = root.obj("header")?.obj("musicImmersiveHeaderRenderer")
        val thumb = extractBestThumbnail(header)
        assertEquals("https://lh3.googleusercontent.com/banner=w1500-h625", (thumb as? ImageSource.Url)?.url)
    }

    @Test
    fun hydrateCachesSuccessesAndRetriesFailures() = runTest {
        val cache = YtmResponseCache(SandboxInMemoryEchoStorage())
        val artists = listOf(artist("UCok", "Good"), artist("Ucbad", "Bad"))
        var fetches = 0
        val out = hydrateArtistCovers(cache, artists) { id ->
            fetches++
            if (id == "UCok") "https://img/ok.jpg" else null
        }
        assertEquals("https://img/ok.jpg", (out[0].cover as? ImageSource.Url)?.url)
        assertNull(out[1].cover)
        assertEquals("https://img/ok.jpg", cache.get("artist-cover:UCok", TTL_ARTIST_COVER_MS))
        // A failed lookup must not be memoised: no cache entry exists for it.
        assertNull(cache.get("artist-cover:Ucbad", TTL_ARTIST_COVER_MS))
        // Next view: the covered artist is skipped, the failed one is retried.
        var refetched = 0
        val again = hydrateArtistCovers(cache, out) {
            refetched++
            "https://img/again.jpg"
        }
        assertEquals(1, refetched)
        assertEquals("https://img/again.jpg", (again[1].cover as? ImageSource.Url)?.url)
        assertEquals(2, fetches)
    }

    @Test
    fun hydrateTreatsLegacyEmptyCacheEntriesAsMisses() = runTest {
        val cache = YtmResponseCache(SandboxInMemoryEchoStorage())
        // Older builds cached "" on failure for a week; poisoned entries must self-heal.
        cache.put("artist-cover:UCx", "")
        var fetched = false
        val out = hydrateArtistCovers(cache, listOf(artist("UCx", "X"))) {
            fetched = true
            "https://img/x.jpg"
        }
        assertEquals(true, fetched)
        assertEquals("https://img/x.jpg", (out[0].cover as? ImageSource.Url)?.url)
        assertEquals("https://img/x.jpg", cache.get("artist-cover:UCx", TTL_ARTIST_COVER_MS))
    }

    @Test
    fun hydrateKeepsExistingCoversAndRespectsTheCap() = runTest {
        val cache = YtmResponseCache(SandboxInMemoryEchoStorage())
        val seen = mutableListOf<String>()
        val artists = (1..10).map { artist("UC$it", "A$it") }
        val out = hydrateArtistCovers(cache, artists) { id ->
            seen += id
            "https://img/$id.jpg"
        }
        // The sequential cap keeps the detail screen from stalling on long credit lists.
        assertEquals(8, seen.size)
        assertNotNull(out[7].cover)
        assertNull(out[8].cover)
    }
}