package org.koitharu.kotatsu.parsers.site.zeistmanga.id

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.NotFoundException
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.time.Instant
import java.time.OffsetDateTime
import java.util.*

@MangaSourceParser("MIKOROKU", "Mikoroku", "id", ContentType.HENTAI)
internal class Mikoroku(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MIKOROKU, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("mikoroku.com", "mikoroku.top")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	private val xhrHeaders: Headers
		get() = Headers.Builder()
			.add("Accept", "application/json, text/plain, */*")
			.add("X-Requested-With", "XMLHttpRequest")
			.add("Referer", "https://$domain/")
			.build()

	// The site loads the Blogger feed cross-site as a script
	private val feedHeaders: Headers
		get() = Headers.Builder()
			.add("Accept", "*/*")
			.add("Referer", "https://$domain/")
			.add("Sec-Fetch-Dest", "script")
			.add("Sec-Fetch-Mode", "no-cors")
			.add("Sec-Fetch-Site", "cross-site")
			.build()

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchCatalog().flatMap { it.genres }.distinctBy { it.lowercase() }.sorted()
			.map { MangaTag(title = it, key = it.lowercase(), source = source) }.toSet(),
		availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.HENTAI),
	)

	// ============================== List ==============================

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		var list = fetchCatalog()

		filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { q ->
			list = list.filter {
				it.title.contains(q, ignoreCase = true) || it.altTitle.orEmpty().contains(q, ignoreCase = true)
			}
		}
		if (filter.types.isNotEmpty()) {
			list = list.filter { e ->
				filter.types.any { t ->
					when (t) {
						ContentType.MANGA -> !e.isNsfw
						ContentType.HENTAI -> e.isNsfw
						else -> false
					}
				}
			}
		}
		if (filter.tags.isNotEmpty()) {
			val wanted = filter.tags.map { it.key }
			list = list.filter { e -> wanted.all { key -> e.genres.any { it.lowercase() == key } } }
		}

		list = when (order) {
			SortOrder.ALPHABETICAL -> list.sortedBy { it.title.lowercase() }
			SortOrder.ALPHABETICAL_DESC -> list.sortedByDescending { it.title.lowercase() }
			SortOrder.POPULARITY -> list.sortedByDescending { it.rating ?: 0.0 }
			else -> list.sortedByDescending { it.updatedAt }
		}

		return list.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE).map { it.toManga() }
	}

	// ============================= Details =============================

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.trimEnd('/').substringAfterLast('/')
		val entry = fetchEntry(slug)
		return entry.toManga().copy(chapters = fetchChapters(entry))
	}

	/** The site's series page falls back to the catalogue while the detail API answers 502. */
	private suspend fun fetchEntry(slug: String): MikorokuEntry {
		val url = "https://$domain/api/manga/$slug"
		return try {
			parseEntry(webClient.httpGet(url, xhrHeaders).parseJson())
		} catch (e: HttpStatusException) {
			if (e.statusCode != 502) throw e
			fetchCatalog().firstOrNull { it.slug == slug } ?: throw NotFoundException("Manga tidak ditemukan", url)
		}
	}

	private suspend fun fetchChapters(entry: MikorokuEntry): List<MangaChapter> {
		val url = BLOGGER_FEED.toHttpUrl().newBuilder()
			.addQueryParameter("alt", "json")
			.addQueryParameter("max-results", "500")
			.addQueryParameter("q", entry.title)
			.build()

		// The site matches posts on the title or slug, ignoring short keys that match too much
		val allKeys = listOf(entry.title, entry.slug).map { it.searchKey() }.filter { it.isNotEmpty() }
		val seriesKeys = allKeys.filter { it.length >= 8 }.ifEmpty { allKeys.filter { it.length >= 4 } }

		val feedEntries = webClient.httpGet(url, feedHeaders).parseJson()
			.optJSONObject("feed")?.optJSONArray("entry").objects()

		return feedEntries
			.filter { e ->
				val title = e.text("title").searchKey()
				seriesKeys.any { title.contains(it) }
			}
			.mapNotNull { e ->
				val number = chapterNumber(e) ?: return@mapNotNull null
				val postId = e.text("id").substringAfterLast("post-").takeIf { it.isNotEmpty() }
					?: return@mapNotNull null
				Triple(number, postId, parseDate(e.text("updated")))
			}
			.distinctBy { it.first }
			.sortedBy { it.first.toDouble() } // oldest first
			.map { (number, postId, date) ->
				val href = "/manga/${entry.slug}/$number?post=$postId"
				MangaChapter(
					id = generateUid(href),
					title = "Chapter $number",
					number = number.toFloat(),
					volume = 0,
					url = href,
					scanlator = null,
					uploadDate = date,
					branch = null,
					source = source,
				)
			}
	}

	// ============================== Pages ==============================

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val postId = chapter.url.substringAfter("?post=", "").takeIf { it.isNotEmpty() }
			?: throw ParseException("Muat ulang daftar chapter", chapter.url.toAbsoluteUrl(domain))
		val url = "$BLOGGER_FEED/$postId".toHttpUrl().newBuilder()
			.addQueryParameter("alt", "json")
			.build()
		val content = webClient.httpGet(url, feedHeaders).parseJson()
			.optJSONObject("entry")?.text("content").orEmpty()

		val pages = Jsoup.parseBodyFragment(content, BLOGGER_FEED).select("img[src]").mapNotNull { img ->
			img.absUrl("src").takeIf { it.isNotEmpty() }?.toFullSize()
		}
		if (pages.isEmpty()) {
			throw ParseException("Halaman chapter tidak ditemukan", chapter.url.toAbsoluteUrl(domain))
		}
		return pages.map { MangaPage(id = generateUid(it), url = it, preview = null, source = source) }
	}

	// ============================== Catalogue ==============================

	private var cache: Pair<Long, List<MikorokuEntry>>? = null

	private suspend fun fetchCatalog(): List<MikorokuEntry> {
		cache?.let { (time, list) -> if (System.currentTimeMillis() - time < CACHE_MS) return list }
		val json = webClient.httpGet("https://$domain/api/catalog/metadata", xhrHeaders).parseJson()
		val list = json.optJSONArray("manga").objects()
			.mapNotNull { runCatching { parseEntry(it) }.getOrNull() }
			.distinctBy { it.slug }
			.filter { it.isListed }
		cache = System.currentTimeMillis() to list
		return list
	}

	private fun parseEntry(o: JSONObject): MikorokuEntry {
		fun strings(name: String): List<String> = o.optJSONArray(name)?.let { arr ->
			(0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() && s != "null" } }
		}.orEmpty()

		val type = o.getStringOrNull("type")
		val genres = strings("genres")
		val tags = strings("tags")
		val nsfw = if (o.isNull("nsfw")) null else o.optBoolean("nsfw")
		return MikorokuEntry(
			slug = o.getString("slug"),
			title = o.getStringOrNull("title")?.trim().orEmpty(),
			altTitle = o.getStringOrNull("altTitle"),
			author = o.getStringOrNull("author")?.trim()?.takeIf { it.isNotEmpty() },
			artist = o.getStringOrNull("artist")?.trim()?.takeIf { it.isNotEmpty() },
			desc = o.getStringOrNull("desc"),
			genres = genres,
			allTags = (listOfNotNull(type?.toTypeName()) + strings("demographic") + genres + tags +
				strings("femaleTags") + strings("maleTags")).distinctBy { it.lowercase() },
			rating = o.optDouble("rating", Double.NaN).takeUnless { it.isNaN() },
			status = o.getStringOrNull("status"),
			type = type,
			isNsfw = nsfw ?: (listOfNotNull(type) + genres + tags)
				.map { it.lowercase().replace('_', ' ').replace('-', ' ') }
				.any { it == "cg" || "cg collection" in it || ADULT_WORDS.any(it::contains) },
			cover = o.getStringOrNull("cover")?.takeIf { it.isNotEmpty() }
				?: o.getStringOrNull("img")?.takeIf { it.isNotEmpty() },
			updatedAt = o.optLong("updatedAt", 0L),
			isListed = o.getStringOrNull("title") != null &&
				!(o.has("isDraft") && o.optBoolean("isDraft", false)) &&
				!type.orEmpty().contains("novel") &&
				o.getStringOrNull("deletedSlug") == null,
		)
	}

	private fun MikorokuEntry.toManga(): Manga {
		val href = "/series/$slug"
		return Manga(
			id = generateUid(href),
			title = title,
			altTitles = altTitle.orEmpty().split(';').map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
			url = href,
			publicUrl = href.toAbsoluteUrl(domain),
			rating = rating?.takeIf { it > 0 }?.let { (it / 10.0).toFloat().coerceIn(0f, 1f) } ?: RATING_UNKNOWN,
			contentRating = if (isNsfw) ContentRating.ADULT else ContentRating.SAFE,
			coverUrl = cover,
			tags = allTags.map { MangaTag(title = it, key = it.lowercase(), source = this@Mikoroku.source) }.toSet(),
			state = when (status) {
				"ongoing" -> MangaState.ONGOING
				"completed" -> MangaState.FINISHED
				"hiatus" -> MangaState.PAUSED
				"dropped" -> MangaState.ABANDONED
				else -> null
			},
			authors = setOfNotNull(author, artist),
			description = desc?.let { Jsoup.parseBodyFragment(it).text() }?.takeIf { it.isNotEmpty() },
			source = source,
		)
	}

	// ============================== Utils ==============================

	private fun chapterNumber(e: JSONObject): String? {
		findChapterNumber(e.text("title"))?.let { return it }
		val alternate = e.optJSONArray("link").objects().firstOrNull { it.optString("rel") == "alternate" }
		return alternate?.optString("href")
			?.let { CHAPTER_URL_REGEX.find(it)?.groupValues?.get(1)?.toChapterNumber() }
	}

	// The site's order: "Chapter N", "第N話", "#N", then the last number
	private fun findChapterNumber(title: String): String? {
		val match = CHAPTER_TITLE_REGEX.find(title)
			?: JAPANESE_CHAPTER_REGEX.find(title)
			?: HASH_CHAPTER_REGEX.find(title)
			?: NUMBER_REGEX.findAll(title).lastOrNull()
		return match?.groupValues?.get(1)?.toChapterNumber()
	}

	private fun String.toChapterNumber(): String? =
		replace(NUMBER_SEPARATOR_REGEX, ".").toDoubleOrNull()?.toString()?.removeSuffix(".0")

	private fun String.searchKey() = lowercase().replace(NON_ALPHANUMERIC_REGEX, "")

	private fun String.toTypeName() = split('_').joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }

	/** Blogger wraps text values as {"$t": "..."} */
	private fun JSONObject.text(name: String): String = optJSONObject(name)?.optString("\$t").orEmpty()

	private fun JSONArray?.objects(): List<JSONObject> =
		if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

	/** Full-size Google-hosted originals, as the site's reader requests them */
	private fun String.toFullSize(): String {
		if (toHttpUrlOrNull()?.host?.endsWith("googleusercontent.com") != true) return this
		return replaceFirst(IMAGE_PATH_SIZE_REGEX, "/s0/").replaceFirst(IMAGE_PARAM_SIZE_REGEX, "=s0")
	}

	private fun parseDate(value: String?): Long {
		if (value.isNullOrBlank()) return 0L
		return runCatching { Instant.parse(value).toEpochMilli() }
			.recoverCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }
			.getOrDefault(0L)
	}

	private companion object {

		const val PAGE_SIZE = 20
		const val CACHE_MS = 5 * 60 * 1000L
		const val BLOGGER_FEED = "https://www.mikodrive.my.id/feeds/posts/default"

		val ADULT_WORDS = listOf("hentai", "doujin", "smut", "adult")

		val CHAPTER_TITLE_REGEX =
			"""(?:chapters?|ch\.?|chap\.?|ep\.?|episode)\s*[:\-]?\s*(\d+(?:[.,．]\d+)?)""".toRegex(RegexOption.IGNORE_CASE)
		val JAPANESE_CHAPTER_REGEX = """第\s*(\d+(?:[.,．]\d+)?)""".toRegex()
		val HASH_CHAPTER_REGEX = """#\s*(\d+(?:[.,．]\d+)?)""".toRegex()
		val NUMBER_REGEX = """(\d+(?:[.,．]\d+)?)""".toRegex()
		val CHAPTER_URL_REGEX = """(?:chapter|ch)[_-]?(\d+(?:[.\-]\d+)?)""".toRegex(RegexOption.IGNORE_CASE)
		val NUMBER_SEPARATOR_REGEX = """[,_．\-]""".toRegex()
		val NON_ALPHANUMERIC_REGEX = """[^a-z0-9]""".toRegex()
		val IMAGE_PATH_SIZE_REGEX = """/(?:s\d+(?:-c)?|w\d+-h\d+(?:-[a-z0-9-]+)?)/""".toRegex(RegexOption.IGNORE_CASE)
		val IMAGE_PARAM_SIZE_REGEX = """=(?:s\d+(?:-c)?|w\d+-h\d+)(?:-[a-z0-9-]+)?(?=$|[?#])""".toRegex(RegexOption.IGNORE_CASE)
	}
}

private class MikorokuEntry(
	val slug: String,
	val title: String,
	val altTitle: String?,
	val author: String?,
	val artist: String?,
	val desc: String?,
	val genres: List<String>,
	val allTags: List<String>,
	val rating: Double?,
	val status: String?,
	val type: String?,
	val isNsfw: Boolean,
	val cover: String?,
	val updatedAt: Long,
	val isListed: Boolean,
)
