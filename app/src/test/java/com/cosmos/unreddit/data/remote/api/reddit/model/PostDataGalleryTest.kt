package com.cosmos.unreddit.data.remote.api.reddit.model

import com.cosmos.unreddit.data.model.GalleryMedia
import com.cosmos.unreddit.data.model.MediaType
import com.cosmos.unreddit.data.model.PostType
import com.cosmos.unreddit.di.NetworkModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PostDataGalleryTest {

    private val moshi = NetworkModule.provideRedditMoshi()
    private val postDataAdapter = moshi.adapter(PostData::class.java)

    private fun samplePostJson(
        isSelf: Boolean = false,
        isGallery: Boolean? = true,
        url: String = "https://www.reddit.com/gallery/abc123",
        galleryDataJson: String? = null,
        mediaMetadataJson: String? = null,
        crosspostsJson: String? = null
    ): String = """
        {
          "subreddit": "testsub",
          "link_flair_richtext": [],
          "author_flair_richtext": [],
          "title": "Test Gallery",
          "subreddit_name_prefixed": "r/testsub",
          "name": "t3_abc123",
          "upvote_ratio": 0.95,
          "total_awards_received": 0,
          "is_original_content": false,
          "link_flair_text": null,
          "author_flair_text": null,
          "gallery_data": ${galleryDataJson ?: "null"},
          "score": 42,
          "post_hint": null,
          "is_self": $isSelf,
          "crosspost_parent_list": ${crosspostsJson ?: "null"},
          "domain": "reddit.com",
          "selftext_html": null,
          "suggested_sort": null,
          "archived": false,
          "over_18": true,
          "preview": null,
          "all_awardings": [],
          "spoiler": false,
          "locked": false,
          "distinguished": null,
          "author": "testuser",
          "num_comments": 5,
          "permalink": "/r/testsub/comments/abc123/test_gallery/",
          "stickied": false,
          "url": "$url",
          "created_utc": 1700000000,
          "media": null,
          "media_metadata": ${mediaMetadataJson ?: "null"},
          "is_gallery": ${isGallery ?: "null"},
          "is_video": false
        }
    """.trimIndent()

    @Test
    fun nsfwGalleryWithNullGalleryDataFallsBackToMediaMetadata() {
        val mediaMetadataJson = """
            {
              "img1": {
                "status": "valid",
                "e": "Image",
                "m": "image/jpeg",
                "o": [{"y": 2482, "x": 3309, "u": "https://preview.redd.it/img1.jpeg?blur=40"}],
                "p": [
                  {"y": 81, "x": 108, "u": "https://preview.redd.it/img1.jpeg?width=108"},
                  {"y": 162, "x": 216, "u": "https://preview.redd.it/img1.jpeg?width=216"}
                ],
                "s": {"y": 2482, "x": 3309, "u": "https://preview.redd.it/img1.jpeg?width=3309"},
                "id": "img1"
              },
              "img2": {
                "status": "valid",
                "e": "Image",
                "m": "image/jpeg",
                "p": [
                  {"y": 200, "x": 200, "u": "https://preview.redd.it/img2.jpeg?width=200"}
                ],
                "s": {"y": 1000, "x": 1000, "u": "https://preview.redd.it/img2.jpeg?width=1000"},
                "id": "img2"
              }
            }
        """.trimIndent()

        val post = postDataAdapter.fromJson(
            samplePostJson(
                isGallery = true,
                galleryDataJson = null,
                mediaMetadataJson = mediaMetadataJson
            )
        )
        assertNotNull(post)
        post!!

        assertEquals(MediaType.REDDIT_GALLERY, post.mediaType)
        assertEquals(PostType.IMAGE, post.postType)
        assertEquals(2, post.gallery.size)
        assertEquals("https://preview.redd.it/img1.jpeg?width=3309", post.gallery[0].url)
        assertEquals("https://preview.redd.it/img1.jpeg?width=216", post.gallery[0].thumbnailUrl)
        assertEquals(GalleryMedia.Type.IMAGE, post.gallery[0].type)
        assertEquals("https://preview.redd.it/img2.jpeg?width=1000", post.gallery[1].url)
        assertEquals("https://preview.redd.it/img1.jpeg?width=3309", post.previewUrl)
    }

    @Test
    fun standardGalleryPreservesGalleryDataOrdering() {
        val galleryDataJson = """
            {
              "items": [
                {"media_id": "second", "id": 1},
                {"media_id": "first", "id": 2}
              ]
            }
        """.trimIndent()
        val mediaMetadataJson = """
            {
              "first": {
                "status": "valid",
                "m": "image/jpeg",
                "s": {"y": 500, "x": 500, "u": "https://preview.redd.it/first.jpeg"},
                "id": "first"
              },
              "second": {
                "status": "valid",
                "m": "image/jpeg",
                "s": {"y": 500, "x": 500, "u": "https://preview.redd.it/second.jpeg"},
                "id": "second"
              }
            }
        """.trimIndent()

        val post = postDataAdapter.fromJson(
            samplePostJson(
                isGallery = true,
                galleryDataJson = galleryDataJson,
                mediaMetadataJson = mediaMetadataJson
            )
        )!!

        assertEquals(2, post.gallery.size)
        assertEquals("https://preview.redd.it/second.jpeg", post.gallery[0].url)
        assertEquals("https://preview.redd.it/first.jpeg", post.gallery[1].url)
    }

    @Test
    fun crosspostedGalleryResolvesFromParentPost() {
        val parentJson = samplePostJson(
            isGallery = true,
            url = "https://www.reddit.com/gallery/parent1",
            galleryDataJson = null,
            mediaMetadataJson = """
                {
                  "pimg1": {
                    "status": "valid",
                    "m": "image/jpeg",
                    "s": {"y": 800, "x": 600, "u": "https://preview.redd.it/pimg1.jpeg"},
                    "id": "pimg1"
                  }
                }
            """.trimIndent()
        )

        val outer = postDataAdapter.fromJson(
            samplePostJson(
                isGallery = null,
                url = "https://www.reddit.com/gallery/parent1",
                galleryDataJson = null,
                mediaMetadataJson = null,
                crosspostsJson = "[$parentJson]"
            )
        )!!

        assertEquals(MediaType.REDDIT_GALLERY, outer.mediaType)
        assertEquals(PostType.IMAGE, outer.postType)
        assertEquals(1, outer.gallery.size)
        assertEquals("https://preview.redd.it/pimg1.jpeg", outer.gallery[0].url)
        assertEquals("https://preview.redd.it/pimg1.jpeg", outer.previewUrl)
    }

    @Test
    fun selfPostWithMediaMetadataDoesNotBecomeGallery() {
        val mediaMetadataJson = """
            {
              "inline1": {
                "status": "valid",
                "m": "image/png",
                "s": {"y": 400, "x": 400, "u": "https://preview.redd.it/inline1.png"},
                "id": "inline1"
              }
            }
        """.trimIndent()

        val post = postDataAdapter.fromJson(
            samplePostJson(
                isSelf = true,
                isGallery = null,
                url = "https://www.reddit.com/r/testsub/comments/abc123/self_post/",
                galleryDataJson = null,
                mediaMetadataJson = mediaMetadataJson
            )
        )!!

        assertEquals(MediaType.NO_MEDIA, post.mediaType)
        assertEquals(PostType.TEXT, post.postType)
        assertTrue(post.gallery.isEmpty())
    }
}
