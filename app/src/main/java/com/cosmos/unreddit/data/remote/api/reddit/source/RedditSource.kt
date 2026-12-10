package com.cosmos.unreddit.data.remote.api.reddit.source

import com.cosmos.unreddit.data.model.Sort
import com.cosmos.unreddit.data.model.TimeSorting
import com.cosmos.unreddit.data.remote.api.reddit.RedditApi
import com.cosmos.unreddit.data.remote.api.reddit.RedditCookieJar
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutChildJsonAdapter
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutUserChild
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutUserChildJsonAdapter
import com.cosmos.unreddit.data.remote.api.reddit.model.AboutUserData
import com.cosmos.unreddit.data.remote.api.reddit.model.Child
import com.cosmos.unreddit.data.remote.api.reddit.model.Listing
import com.cosmos.unreddit.data.remote.api.reddit.model.ListingData
import com.cosmos.unreddit.data.remote.api.reddit.model.ListingJsonAdapter
import com.cosmos.unreddit.data.remote.api.reddit.model.MoreChildren
import com.cosmos.unreddit.data.remote.api.reddit.model.MoreChildrenJsonAdapter
import com.cosmos.unreddit.data.remote.api.reddit.model.PostChild
import com.cosmos.unreddit.data.remote.api.reddit.model.Subreddit
import com.cosmos.unreddit.data.remote.api.reddit.scraper.Over18Scraper
import com.cosmos.unreddit.data.remote.api.reddit.scraper.ShredditCommentScraper
import com.cosmos.unreddit.data.remote.api.reddit.scraper.ShredditSearchScraper
import com.cosmos.unreddit.data.remote.api.reddit.scraper.UserScaper
import com.cosmos.unreddit.di.DispatchersModule.IoDispatcher
import com.cosmos.unreddit.di.NetworkModule.RedditMoshi
import com.cosmos.unreddit.di.NetworkModule.RedditOfficial
import com.cosmos.unreddit.di.NetworkModule.RedditScrap
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RedditSource @Inject constructor(
    @RedditOfficial private val redditApi: RedditApi,
    @RedditScrap private val shredditApi: RedditApi,
    private val cookieJar: RedditCookieJar,
    @RedditMoshi moshi: Moshi,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : BaseRedditSource {

    private val listingAdapter = ListingJsonAdapter(moshi)
    private val aboutChildAdapter = AboutChildJsonAdapter(moshi)
    private val aboutUserChildAdapter = AboutUserChildJsonAdapter(moshi)
    private val moreChildrenAdapter = MoreChildrenJsonAdapter(moshi)

    override suspend fun getSubreddit(
        subreddit: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        val normalized = subreddit.trim()
        val isAll = normalized.equals("all", ignoreCase = true)
        val isPopular = normalized.equals("popular", ignoreCase = true)

        val response = when {
            (isAll || isPopular) && (sort == Sort.NEW || sort == Sort.RISING) -> {
                redditApi.getFrontpage(sort, timeSorting, after)
            }
            isAll -> {
                redditApi.getSubreddit("all-none", sort, timeSorting, after)
            }
            else -> {
                val encodedSubreddit = normalized.replace("+", "%2B")
                redditApi.getSubreddit(encodedSubreddit, sort, timeSorting, after)
            }
        }
        listingAdapter.fromJson(response.source()) ?: throw IOException()
    }

    override suspend fun getSubredditInfo(subreddit: String): Child = withContext(ioDispatcher) {
        val response = redditApi.getSubredditInfo(subreddit)
        aboutChildAdapter.fromJson(response.source()) ?: throw IOException()
    }

    override suspend fun searchInSubreddit(
        subreddit: String,
        query: String,
        sort: Sort?,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        val encodedSubreddit = subreddit.replace("+", "%2B")
        try {
            val response = redditApi.searchInSubreddit(
                subreddit = encodedSubreddit,
                query = query,
                sort = sort,
                timeSorting = timeSorting,
                after = after
            )
            listingAdapter.fromJson(response.source()) ?: throw IOException()
        } catch (_: Exception) {
            val response = shredditApi.searchInSubredditShreddit(
                subreddit = encodedSubreddit,
                query = query,
                sort = sort,
                timeSorting = timeSorting,
                cursor = after
            )
            resolvePostSearchListing(response.string())
        }
    }

    override suspend fun getPost(permalink: String, limit: Int?, sort: Sort): List<Listing> =
        withContext(ioDispatcher) {
            val cleanPermalink = permalink.substringBefore("?").trim('/')
            val segments = cleanPermalink.split("/").filter { it.isNotBlank() }
            val commentsIdx = segments.indexOf("comments")

            val postId: String
            val commentId: String?

            if (commentsIdx != -1 && commentsIdx + 1 < segments.size) {
                postId = segments[commentsIdx + 1].removePrefix("t3_")
                commentId = if (commentsIdx + 3 < segments.size) {
                    segments[commentsIdx + 3].removePrefix("t1_").takeIf { it.isNotBlank() }
                } else {
                    null
                }
            } else {
                postId = segments.lastOrNull()?.removePrefix("t3_")
                    ?: throw IOException("Invalid permalink")
                commentId = null
            }

            val fullPostId = "t3_$postId"
            val postResponse = redditApi.getPostById(fullPostId)
            val postListing = listingAdapter.fromJson(postResponse.source()) ?: throw IOException()
            val postData = (postListing.data.children.firstOrNull() as? PostChild)?.data
                ?: throw IOException("Post not found")

            val shredditUrl = buildString {
                append("https://www.reddit.com/svc/shreddit/comments/r/")
                append(postData.subreddit)
                append("/")
                append(fullPostId)
                if (commentId != null) {
                    append("/t1_")
                    append(commentId)
                }
            }

            val commentsListing = try {
                val commentsResponse = shredditApi.getShredditComments(shredditUrl, sort)
                val html = commentsResponse.string()
                val isBlockedOrChallenge = !html.contains("shreddit-comment", ignoreCase = true) &&
                    (html.contains("blocked by network security", ignoreCase = true) ||
                        html.contains("namedItem(\"solution\")") ||
                        (postData.isOver18 && (
                            html.contains("nsfw-blocking", ignoreCase = true) ||
                                html.contains("xpromo-nsfw", ignoreCase = true) ||
                                html.contains("mature content", ignoreCase = true) ||
                                html.contains("confirm your age", ignoreCase = true) ||
                                html.contains("log in to view", ignoreCase = true)
                            )))
                if (isBlockedOrChallenge) {
                    Listing(
                        "Listing",
                        ListingData(
                            COMMENT_FETCH_ERROR_MARKER,
                            403,
                            emptyList(),
                            if (postData.isOver18) {
                                "Reddit restricts anonymous access to NSFW comments"
                            } else {
                                "Blocked by Reddit verification"
                            },
                            null
                        )
                    )
                } else {
                    ShredditCommentScraper(
                        ioDispatcher = ioDispatcher,
                        linkId = postData.name,
                        subredditPrefixed = postData.prefixedSubreddit
                    ).scrap(html)
                }
            } catch (e: retrofit2.HttpException) {
                Listing(
                    "Listing",
                    ListingData(
                        COMMENT_FETCH_ERROR_MARKER,
                        e.code(),
                        emptyList(),
                        e.message(),
                        null
                    )
                )
            } catch (e: Exception) {
                Listing(
                    "Listing",
                    ListingData(
                        COMMENT_FETCH_ERROR_MARKER,
                        null,
                        emptyList(),
                        e.message,
                        null
                    )
                )
            }

            listOf(postListing, commentsListing)
        }

    override suspend fun getMoreChildren(children: String, linkId: String): MoreChildren =
        withContext(ioDispatcher) {
            if (children.contains("|")) {
                val parts = children.split("|")
                if (parts.size < 4) throw IOException("Invalid more-comments token")
                val morePath = parts[0]
                val cursor = parts[1]
                val parentId = parts[2]
                val depth = parts[3].toIntOrNull() ?: 0

                val fullUrl = buildString {
                    if (morePath.startsWith("http")) {
                        append(morePath)
                    } else {
                        append("https://www.reddit.com")
                        if (!morePath.startsWith("/")) append("/")
                        append(morePath)
                    }
                    if (!morePath.contains("render-mode=")) {
                        append(if (morePath.contains("?")) "&" else "?")
                        append("render-mode=partial")
                    }
                }

                val subreddit = morePath.substringAfter("/more-comments/", "")
                    .removePrefix("r/")
                    .substringBefore("/")
                    .substringBefore("?")
                    .ifBlank { "all" }

                if (cookieJar.getCookieValue("csrf_token").isNullOrEmpty()) {
                    try {
                        shredditApi.getSubredditPage("https://www.reddit.com/r/$subreddit/")
                    } catch (_: Exception) {
                    }
                }

                val csrfToken = cookieJar.getCookieValue("csrf_token").orEmpty()
                val formBody = FormBody.Builder()
                    .add("cursor", cursor)
                    .add("csrf_token", csrfToken)
                    .build()

                val response = shredditApi.getShredditMoreComments(fullUrl, formBody)
                val fullLinkId = if (linkId.startsWith("t3_")) linkId else "t3_$linkId"
                ShredditCommentScraper(
                    ioDispatcher = ioDispatcher,
                    linkId = fullLinkId,
                    subredditPrefixed = "r/$subreddit",
                    fallbackParentId = parentId,
                    fallbackDepth = depth
                ).scrapMoreChildren(response.string())
            } else {
                val response = redditApi.getMoreChildren(children, linkId)
                moreChildrenAdapter.fromJson(response.source()) ?: throw IOException()
            }
        }

    override suspend fun getUserInfo(user: String): Child = withContext(ioDispatcher) {
        val jsonAttempts: List<suspend () -> String> = listOf(
            { redditApi.getUserInfo(user).string() },
            { shredditApi.getUserInfoPublic(user).string() },
            { shredditApi.getUserInfoOldJson(user).string() }
        )

        for (attempt in jsonAttempts) {
            try {
                val rawJson = attempt()
                val parsed = parseAboutUserJson(rawJson)
                if (parsed != null && !parsed.data.isSuspended) {
                    return@withContext parsed
                }
            } catch (e: retrofit2.HttpException) {
                if (e.code() == 404) throw e
            } catch (_: Exception) {
            }
        }

        try {
            val scrapResponse = shredditApi.getUserPosts(user, Sort.HOT, null)
            val over18Scraper = Over18Scraper(ioDispatcher)
            val dest = over18Scraper.scrap(scrapResponse.string())
            val scrapedChild = if (dest == null) {
                val doc = over18Scraper.document ?: error("Document cannot be null")
                UserScaper(ioDispatcher).scrap(doc, null)
            } else {
                val requestBody = FormBody.Builder().add("over18", "yes").build()
                val consentResponse = shredditApi.consentOver18(requestBody, dest)
                UserScaper(ioDispatcher).scrap(null, consentResponse.string())
            } as? AboutUserChild

            if (scrapedChild != null && scrapedChild.data.name.isNotBlank()) {
                return@withContext scrapedChild
            }
        } catch (_: Exception) {
        }

        AboutUserChild(
            AboutUserData(
                isSuspended = false,
                isEmployee = false,
                subreddit = null,
                id = null,
                iconImg = null,
                linkKarma = 0,
                totalKarma = 0,
                name = user,
                created = 0L,
                snoovatarImg = null,
                commentKarma = 0
            )
        )
    }

    private fun parseAboutUserJson(rawJson: String): AboutUserChild? {
        runCatching {
            aboutUserChildAdapter.fromJson(rawJson)
        }.getOrNull()?.let { return it }

        return runCatching {
            val root = org.json.JSONObject(rawJson)
            val data = root.optJSONObject("data") ?: return null
            val name = data.optString("name", "")
            if (name.isBlank() && !data.optBoolean("is_suspended", false)) return null

            val subObj = data.optJSONObject("subreddit")
            val subreddit = subObj?.let { s ->
                Subreddit(
                    bannerImg = s.optString("banner_img").takeIf { it.isNotBlank() && it != "null" },
                    communityIcon = s.optString("community_icon").takeIf { it.isNotBlank() && it != "null" },
                    iconColor = s.optString("icon_color", ""),
                    headerImg = s.optString("header_img").takeIf { it.isNotBlank() && it != "null" },
                    title = s.optString("title", ""),
                    over18 = s.optBoolean("over_18", false),
                    primaryColor = s.optString("primary_color", ""),
                    iconImg = s.optString("icon_img", ""),
                    description = s.optString("description", ""),
                    subscribers = s.optInt("subscribers", 0),
                    displayNamePrefixed = s.optString("display_name_prefixed", ""),
                    keyColor = s.optString("key_color", ""),
                    name = s.optString("name", ""),
                    isDefaultBanner = s.optBoolean("is_default_banner", true),
                    url = s.optString("url", ""),
                    publicDescription = s.optString("public_description", "")
                )
            }

            val createdSec = data.optDouble("created_utc", 0.0).let {
                if (it.isNaN() || it <= 0.0) 0L else it.toLong()
            }

            AboutUserChild(
                AboutUserData(
                    isSuspended = data.optBoolean("is_suspended", false),
                    isEmployee = data.optBoolean("is_employee", false),
                    subreddit = subreddit,
                    id = data.optString("id").takeIf { it.isNotBlank() && it != "null" },
                    iconImg = data.optString("icon_img").takeIf { it.isNotBlank() && it != "null" },
                    linkKarma = data.optInt("link_karma", 0),
                    totalKarma = data.optInt("total_karma", 0),
                    name = name,
                    created = createdSec,
                    snoovatarImg = data.optString("snoovatar_img").takeIf { it.isNotBlank() && it != "null" },
                    commentKarma = data.optInt("comment_karma", 0)
                )
            )
        }.getOrNull()
    }

    override suspend fun getUserPosts(
        user: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        val response = redditApi.getUserPosts(user, sort, timeSorting, after)
        listingAdapter.fromJson(response.source()) ?: throw IOException()
    }

    override suspend fun getUserComments(
        user: String,
        sort: Sort,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        val response = redditApi.getUserComments(user, sort, timeSorting, after)
        listingAdapter.fromJson(response.source()) ?: throw IOException()
    }

    override suspend fun searchPost(
        query: String,
        sort: Sort?,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        try {
            val response = redditApi.searchPost(query, sort, timeSorting, after)
            listingAdapter.fromJson(response.source()) ?: throw IOException()
        } catch (_: Exception) {
            val response = shredditApi.searchShreddit(
                query = query,
                type = "posts",
                sort = sort,
                timeSorting = timeSorting,
                cursor = after
            )
            resolvePostSearchListing(response.string())
        }
    }

    override suspend fun searchUser(
        query: String,
        sort: Sort?,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        try {
            val response = redditApi.searchUser(query, sort, timeSorting, after)
            listingAdapter.fromJson(response.source()) ?: throw IOException()
        } catch (_: Exception) {
            val response = shredditApi.searchShreddit(
                query = query,
                type = "people",
                sort = sort,
                timeSorting = timeSorting,
                cursor = after
            )
            ShredditSearchScraper(ioDispatcher).scrapUserSearch(response.string())
        }
    }

    override suspend fun searchSubreddit(
        query: String,
        sort: Sort?,
        timeSorting: TimeSorting?,
        after: String?
    ): Listing = withContext(ioDispatcher) {
        try {
            val response = redditApi.searchSubreddit(query, sort, timeSorting, after)
            listingAdapter.fromJson(response.source()) ?: throw IOException()
        } catch (_: Exception) {
            val response = shredditApi.searchShreddit(
                query = query,
                type = "communities",
                sort = sort,
                timeSorting = timeSorting,
                cursor = after
            )
            ShredditSearchScraper(ioDispatcher).scrapSubredditSearch(response.string())
        }
    }

    private suspend fun resolvePostSearchListing(html: String): Listing = coroutineScope {
        val searchResult = ShredditSearchScraper(ioDispatcher).scrapPostSearch(html)
        val children = searchResult.postIds.map { postId ->
            async {
                val oauthPost = runCatching {
                    val postResponse = redditApi.getPostById(postId)
                    val postListing = listingAdapter.fromJson(postResponse.source())
                    postListing?.data?.children?.firstOrNull() as? PostChild
                }.getOrNull()
                oauthPost ?: searchResult.fallbackPosts[postId]
            }
        }.awaitAll().filterNotNull()

        Listing(
            "Listing",
            ListingData(
                modhash = null,
                dist = children.size,
                children = children,
                after = searchResult.after,
                before = null
            )
        )
    }

    companion object {
        const val COMMENT_FETCH_ERROR_MARKER = "COMMENT_FETCH_ERROR"
    }
}
