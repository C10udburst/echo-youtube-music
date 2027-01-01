package dev.brahmkshatriya.echo.extension.ytm

import dev.brahmkshatriya.echo.models.Album
import dev.brahmkshatriya.echo.models.CategoryColor
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YtmSiteParityTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun obj(text: String) = json.parseToJsonElement(text).jsonObject

    @Test
    fun homeTabsPrependAllAndAppendExploreAroundChips() {
        val chips = listOf(
            Tab("p_pod", "Podcasts", mapOf("browseId" to "FEmusic_home", "params" to "p_pod")),
            Tab("p_rom", "Romance", mapOf("browseId" to "FEmusic_home", "params" to "p_rom")),
        )
        val tabs = buildHomeTabs(chips)
        assertEquals(listOf("All", "Podcasts", "Romance", "Explore"), tabs.map { it.title })
        assertEquals("FEmusic_home", tabs.first().extras["browseId"])
        assertNull(tabs.first().extras["params"])
        assertEquals("FEmusic_explore", tabs.last().extras["browseId"])
    }

    @Test
    fun songMixesCarouselRendersAsHorizontalTrackListWithAlbumAndPlays() {
        val root = obj(
            """
            {
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [{
                            "musicCarouselShelfRenderer": {
                              "numItemsPerColumn": "4",
                              "header": {
                                "musicCarouselShelfBasicHeaderRenderer": {
                                  "title": { "runs": [{ "text": "Song mixes" }] },
                                  "moreContentButton": {
                                    "buttonRenderer": {
                                      "text": { "runs": [{ "text": "Play all" }] },
                                      "navigationEndpoint": { "watchEndpoint": { "videoId": "vid1" } }
                                    }
                                  }
                                }
                              },
                              "contents": [{
                                "musicResponsiveListItemRenderer": {
                                  "playlistItemData": { "videoId": "XPDec1vxj6s" },
                                  "flexColumns": [
                                    { "musicResponsiveListItemFlexColumnRenderer": {
                                      "text": { "runs": [{ "text": "Tu Mil Jaaye" }] }
                                    } },
                                    { "musicResponsiveListItemFlexColumnRenderer": {
                                      "text": { "runs": [
                                        {
                                          "text": "Arijit Singh",
                                          "navigationEndpoint": { "browseEndpoint": {
                                            "browseId": "UCarijit",
                                            "browseEndpointContextSupportedConfigs": {
                                              "browseEndpointContextMusicConfig": { "pageType": "MUSIC_PAGE_TYPE_ARTIST" }
                                            }
                                          } }
                                        },
                                        { "text": " • " },
                                        { "text": "246M plays" }
                                      ] }
                                    } },
                                    { "musicResponsiveListItemFlexColumnRenderer": {
                                      "text": { "runs": [{
                                        "text": "King",
                                        "navigationEndpoint": { "browseEndpoint": {
                                          "browseId": "MPREb_king",
                                          "browseEndpointContextSupportedConfigs": {
                                            "browseEndpointContextMusicConfig": { "pageType": "MUSIC_PAGE_TYPE_ALBUM" }
                                          }
                                        } }
                                      }] }
                                    } }
                                  ]
                                }
                              }]
                            }
                          }]
                        }
                      }
                    }
                  }]
                }
              }
            }
            """.trimIndent(),
        )

        val page = parseHomePage(root, isFirstPage = false)
        val shelf = assertIs<FeedItem.TrackList>(page.items.single())
        assertEquals("Song mixes", shelf.title)
        assertEquals(FeedItem.Layout.Horizontal, shelf.layout)
        val track = shelf.tracks.single()
        assertEquals("XPDec1vxj6s", track.id)
        assertEquals("Arijit Singh • 246M plays • King", track.subtitle)
        assertEquals(246_000_000L, track.plays)
        assertEquals("MPREb_king", track.album?.id)
        assertEquals("King", track.album?.title)
    }

    @Test
    fun twoRowCarouselCarriesStraplineSubtitleExplicitAndAlbumType() {
        val root = obj(
            """
            {
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [{
                            "musicCarouselShelfRenderer": {
                              "header": {
                                "musicCarouselShelfBasicHeaderRenderer": {
                                  "strapline": { "runs": [{ "text": "MUSIC THAT'S HOT AND HAPPENING!" }] },
                                  "title": { "runs": [{ "text": "India's biggest hits" }] }
                                }
                              },
                              "contents": [{
                                "musicTwoRowItemRenderer": {
                                  "title": { "runs": [{ "text": "Single Drop" }] },
                                  "subtitle": { "runs": [
                                    { "text": "Single" },
                                    { "text": " • " },
                                    { "text": "Artist A" }
                                  ] },
                                  "subtitleBadges": [{
                                    "musicInlineBadgeRenderer": {
                                      "icon": { "iconType": "MUSIC_EXPLICIT_BADGE" }
                                    }
                                  }],
                                  "navigationEndpoint": {
                                    "browseEndpoint": {
                                      "browseId": "MPREb_single1",
                                      "browseEndpointContextSupportedConfigs": {
                                        "browseEndpointContextMusicConfig": { "pageType": "MUSIC_PAGE_TYPE_ALBUM" }
                                      }
                                    }
                                  }
                                }
                              }]
                            }
                          }]
                        }
                      }
                    }
                  }]
                }
              }
            }
            """.trimIndent(),
        )

        val page = parseHomePage(root, isFirstPage = false)
        val section = assertIs<FeedItem.Section>(page.items.single())
        assertEquals("India's biggest hits", section.title)
        assertEquals("MUSIC THAT'S HOT AND HAPPENING!", section.subtitle)
        assertEquals(FeedItem.Layout.Horizontal, section.layout)
        val album = assertIs<Album>(section.items.single())
        assertEquals(Album.Type.Single, album.type)
        assertTrue(album.isExplicit)
    }

    @Test
    fun moodsNavigationButtonsRenderAsColoredCategories() {
        val root = obj(
            """
            {
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [{
                            "musicCarouselShelfRenderer": {
                              "header": {
                                "musicCarouselShelfBasicHeaderRenderer": {
                                  "title": { "runs": [{ "text": "Moods & genres" }] }
                                }
                              },
                              "contents": [{
                                "musicNavigationButtonRenderer": {
                                  "buttonText": { "runs": [{ "text": "Chill" }] },
                                  "solid": { "leftStripeColor": 4288988671 },
                                  "clickCommand": {
                                    "browseEndpoint": {
                                      "browseId": "FEmusic_moods_and_genres_category",
                                      "params": "ggMPOg1uX1JOQWZFeDByc2Jm"
                                    }
                                  }
                                }
                              }]
                            }
                          }]
                        }
                      }
                    }
                  }]
                }
              }
            }
            """.trimIndent(),
        )

        val page = parseHomePage(root, isFirstPage = false)
        val cats = assertIs<FeedItem.Categories>(page.items.single())
        assertEquals("Moods & genres", cats.title)
        assertEquals(FeedItem.Layout.Horizontal, cats.layout)
        val chill = cats.categories.single()
        assertEquals("Chill", chill.title)
        assertEquals(CategoryColor.Custom("#A4C5FF"), chill.backgroundColor)
        assertEquals("FEmusic_moods_and_genres_category", chill.feed?.extras?.get("browseId"))
        assertEquals("ggMPOg1uX1JOQWZFeDByc2Jm", chill.feed?.extras?.get("params"))
        assertFalse("FEmusic_moods_and_genres".isLibraryScoped())
        assertFalse("FEmusic_moods_and_genres_category".isLibraryScoped())
    }

    @Test
    fun podcastEpisodeCarouselUsesMultiRowRenderer() {
        val root = obj(
            """
            {
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [{
                            "musicCarouselShelfRenderer": {
                              "numItemsPerColumn": "3",
                              "header": {
                                "musicCarouselShelfBasicHeaderRenderer": {
                                  "title": { "runs": [{ "text": "Popular episodes" }] }
                                }
                              },
                              "contents": [{
                                "musicMultiRowListItemRenderer": {
                                  "title": { "runs": [{ "text": "Episode 42" }] },
                                  "secondTitle": { "runs": [{
                                    "text": "Great Show",
                                    "navigationEndpoint": { "browseEndpoint": { "browseId": "MPSPPLshow1" } }
                                  }] },
                                  "subtitle": { "runs": [{ "text": "456K views" }, { "text": " • " }, { "text": "1d ago" }] },
                                  "onTap": { "watchEndpoint": { "videoId": "ep42" } }
                                }
                              }]
                            }
                          }]
                        }
                      }
                    }
                  }]
                }
              }
            }
            """.trimIndent(),
        )

        val page = parseHomePage(root, isFirstPage = false)
        val shelf = assertIs<FeedItem.TrackList>(page.items.single())
        assertEquals("Popular episodes", shelf.title)
        assertEquals(FeedItem.Layout.Horizontal, shelf.layout)
        val ep = shelf.tracks.single()
        assertEquals(Track.Type.Podcast, ep.type)
        assertEquals("Great Show • 456K views • 1d ago", ep.subtitle)
        assertEquals(456_000L, ep.plays)
        assertEquals("MPSPPLshow1", ep.album?.id)
    }

    @Test
    fun unfilteredSearchUnwrapsItemSectionRenderersAndCardShelf() {
        val root = obj(
            """
            {
              "contents": {
                "tabbedSearchResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "content": {
                        "sectionListRenderer": {
                          "contents": [
                            {
                              "musicCardShelfRenderer": {
                                "header": { "musicCardShelfHeaderBasicRenderer": { "title": { "runs": [{ "text": "Top result" }] } } },
                                "title": { "runs": [{
                                  "text": "Arijit Singh",
                                  "navigationEndpoint": { "browseEndpoint": {
                                    "browseId": "UCDxKh1gFWeYsqePvgVzmPoQ",
                                    "browseEndpointContextSupportedConfigs": {
                                      "browseEndpointContextMusicConfig": { "pageType": "MUSIC_PAGE_TYPE_ARTIST" }
                                    }
                                  } }
                                }] },
                                "subtitle": { "runs": [{ "text": "Artist • 711M monthly audience" }] }
                              }
                            },
                            {
                              "itemSectionRenderer": {
                                "contents": [{
                                  "musicResponsiveListItemRenderer": {
                                    "playlistItemData": { "videoId": "songA" },
                                    "flexColumns": [
                                      { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Tum Hi Ho" }] } } },
                                      { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Song • Arijit Singh" }] } } }
                                    ]
                                  }
                                }]
                              }
                            }
                          ]
                        }
                      }
                    }
                  }]
                }
              }
            }
            """.trimIndent(),
        )

        val page = parseSearchPage(root)
        assertEquals(3, page.items.size)
        assertIs<FeedItem.Header>(page.items[0])
        assertEquals("UCDxKh1gFWeYsqePvgVzmPoQ", assertIs<FeedItem.Media>(page.items[1]).item.id)
        assertEquals("songA", assertIs<FeedItem.Media>(page.items[2]).item.id)
    }

    @Test
    fun artistHeaderReadsLiveSubscriptionButtonAndMonthlyListeners() {
        val root = obj(
            """
            {
              "header": {
                "musicImmersiveHeaderRenderer": {
                  "title": { "runs": [{ "text": "Arijit Singh" }] },
                  "monthlyListenerCount": { "runs": [{ "text": "711M monthly audience" }] },
                  "subscriptionButton": {
                    "subscribeButtonRenderer": {
                      "subscribed": true,
                      "subscriberCountText": { "runs": [{ "text": "6.68M" }] }
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )

        val artist = parseArtistHeader("UC1", root, "Fallback")
        assertEquals("711M monthly audience", artist.subtitle)
        assertEquals("true", artist.extras["subscribed"])
        assertEquals("6680000", artist.extras["followerCount"])
        assertEquals(7_500_000_000L, parseCompactCount("7.5bn plays"))
    }

    @Test
    fun dynamicBrowseFeedHandlesTwoColumnPlaylistResponses() {
        val root = obj(
            """
            {
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "secondaryContents": {
                    "sectionListRenderer": {
                      "contents": [{
                        "musicPlaylistShelfRenderer": {
                          "contents": [{
                            "musicResponsiveListItemRenderer": {
                              "playlistItemData": { "videoId": "tr1" },
                              "flexColumns": [
                                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Trending #1" }] } } }
                              ]
                            }
                          }]
                        }
                      }]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        )

        val page = parseBrowseFeedPage(root)
        assertEquals(1, page.items.size)
        assertEquals("tr1", assertIs<FeedItem.Media>(page.items.single()).item.id)
        assertNotNull(page.buttons)
        assertTrue(page.buttons!!.showPlayAndShuffle)
    }

    @Test
    fun autoRegionOmitsGlFromClientContext() {
        val client = InnerTubeClient(HttpClient())
        client.gl = null
        val ctxAuto = client.buildContext(YtmClients.WEB_REMIX).obj("client")!!
        assertFalse(ctxAuto.containsKey("gl"))

        client.gl = "IN"
        val ctxIn = client.buildContext(YtmClients.WEB_REMIX).obj("client")!!
        assertEquals("IN", ctxIn.str("gl"))
    }
}
