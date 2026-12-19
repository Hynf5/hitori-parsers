package org.koitharu.kotatsu.parsers.site.id

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.time.Instant
import java.util.*

@MangaSourceParser("HATSU", "Hatsu", "id")
internal class Hatsu(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.HATSU, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("new.hatsu.to")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	private val apiHeaders: Headers
		get() = Headers.Builder()
			.add("Accept", "application/json, text/plain, */*")
			.add("X-Requested-With", "XMLHttpRequest")
			.add("Referer", "https://$domain/")
			.build()

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
		SortOrder.NEWEST,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchGenres(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
		availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
	)

	// ============================== List ==============================

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		// "Project" is a separate endpoint that takes none of the other filters
		if (filter.tags.any { it.key == PROJECT_KEY }) {
			val projectUrl = "https://$domain/api/public/manga/project".toHttpUrl().newBuilder()
				.addQueryParameter("layout", "vertical")
				.addQueryParameter("page", page.toString())
				.addQueryParameter("limit", PAGE_SIZE.toString())
				.build()
			val projectData = webClient.httpGet(projectUrl, apiHeaders).parseData()
			return parseMangaItems(projectData.getJSONArray("project"))
		}

		val url = "https://$domain/api/public/library/search".toHttpUrl().newBuilder().apply {
			addQueryParameter("page", page.toString())
			addQueryParameter("limit", PAGE_SIZE.toString())

			val (sortBy, direction) = when (order) {
				SortOrder.UPDATED -> "updated" to "desc"
				SortOrder.ALPHABETICAL -> "title" to "asc"
				SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
				SortOrder.NEWEST -> "created" to "desc"
				else -> "popular" to "desc"
			}
			addQueryParameter("sortBy", sortBy)
			addQueryParameter("sort", direction)

			filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("query", it) }

			// the API matches titles with any of the selected genres
			filter.tags.forEach { addQueryParameter("genre", it.key) }

			filter.types.firstOrNull()?.let {
				when (it) {
					ContentType.MANGA -> addQueryParameter("type", "MANGA")
					ContentType.MANHWA -> addQueryParameter("type", "MANHWA")
					ContentType.MANHUA -> addQueryParameter("type", "MANHUA")
					else -> {}
				}
			}
			filter.states.firstOrNull()?.let {
				when (it) {
					MangaState.ONGOING -> addQueryParameter("status", "ONGOING")
					MangaState.FINISHED -> addQueryParameter("status", "COMPLETED")
					else -> {}
				}
			}
		}.build()

		val data = webClient.httpGet(url, apiHeaders).parseData()
		return parseMangaItems(data.getJSONArray("mangas"))
	}

	private fun parseMangaItems(array: org.json.JSONArray): List<Manga> = array.mapJSON { item ->
		val href = "/manga/${item.getString("slug")}"
		Manga(
			id = generateUid(href),
			title = item.getString("title"),
			altTitles = emptySet(),
			url = href,
			publicUrl = href.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = item.getStringOrNull("featuredImage"),
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	// ============================= Details =============================

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.trimEnd('/').substringAfterLast('/')
		val url = "https://$domain/api/public/manga/$slug"
		val data = webClient.httpGet(url, apiHeaders).parseData()

		val metadata = data.optJSONObject("metadata")
		val genreNames = metadata?.optJSONArray("genre")?.mapJSON { it.getString("name") }.orEmpty()
		val tags = genreNames.map {
			MangaTag(title = it, key = it.lowercase().replace(' ', '-'), source = source)
		}.toSet()

		val title = data.getString("title")
		val altTitles = metadata?.optJSONArray("alternateTitles")
			?.let { arr -> (0 until arr.length()).map { arr.getString(it) } }
			.orEmpty()
			.filterNot { it.equals(title, ignoreCase = true) }
			.toSet()

		val authors = LinkedHashSet<String>().apply {
			metadata?.optJSONArray("author")?.mapJSON { it.getString("name") }?.let(::addAll)
			metadata?.optJSONArray("artist")?.mapJSON { it.getString("name") }?.let(::addAll)
		}

		val state = when (data.getStringOrNull("status")) {
			"ONGOING" -> MangaState.ONGOING
			"COMPLETED" -> MangaState.FINISHED
			"HIATUS" -> MangaState.PAUSED
			"CANCELLED" -> MangaState.ABANDONED
			else -> null
		}

		val score = metadata?.getDoubleOrDefault("score", 0.0) ?: 0.0
		val lowerGenres = genreNames.map { it.lowercase() }
		val contentRating = when {
			lowerGenres.any { it in ADULT_GENRES } -> ContentRating.ADULT
			lowerGenres.any { it in SUGGESTIVE_GENRES } -> ContentRating.SUGGESTIVE
			else -> ContentRating.SAFE
		}

		val chapters = data.getJSONObject("chapters").getJSONArray("chapters")
			.mapJSON { it }
			// API order is not guaranteed, Kotatsu wants oldest first
			.sortedBy { it.getDouble("number") }
			.mapChapters { _, ch ->
				val number = ch.getDouble("number").toFloat()
				val numberText = number.toString().removeSuffix(".0")
				val href = "/manga/$slug/chapter-$numberText"
				MangaChapter(
					id = generateUid(href),
					title = "Chapter $numberText",
					number = number,
					volume = 0,
					url = href,
					scanlator = null,
					uploadDate = parseDate(ch.getStringOrNull("createdAt")),
					branch = null,
					source = source,
				)
			}

		return manga.copy(
			title = title,
			altTitles = altTitles,
			authors = authors,
			tags = tags,
			state = state,
			contentRating = contentRating,
			rating = if (score > 0) (score / 10.0).toFloat().coerceIn(0f, 1f) else RATING_UNKNOWN,
			coverUrl = data.getStringOrNull("featuredImage") ?: manga.coverUrl,
			description = data.getStringOrNull("description")?.let { Jsoup.parseBodyFragment(it).text() },
			chapters = chapters,
		)
	}

	// ============================== Pages ==============================

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val slug = chapter.url.substringAfter("/manga/").substringBeforeLast("/chapter-")
		val number = chapter.url.substringAfterLast("/chapter-")
		val url = "https://$domain/api/public/chapter/$number".toHttpUrl().newBuilder()
			.addQueryParameter("mangaSlug", slug)
			.build()
		val headers = apiHeaders.newBuilder()
			.set("Referer", chapter.url.toAbsoluteUrl(domain))
			.build()
		val data = webClient.httpGet(url, headers).parseData()

		return data.getJSONArray("medias").mapJSON { it }
			.sortedBy { it.getInt("pageNumber") }
			.map { media ->
				val imageUrl = media.getString("filePath")
				MangaPage(
					id = generateUid(imageUrl),
					url = imageUrl,
					preview = null,
					source = source,
				)
			}
	}

	// ============================== Utils ==============================

	private suspend fun fetchGenres(): Set<MangaTag> {
		val data = webClient.httpGet("https://$domain/api/user/genres", apiHeaders).parseData()
		val genres = data.getJSONArray("allGenres").mapJSON {
			MangaTag(title = it.getString("name"), key = it.getString("id"), source = source)
		}
			// the site may already have a real genre called "Project"; hide it so only the pseudo-genre below is shown
			.filterNot { it.title.equals("Project", ignoreCase = true) }
		// pseudo-genre: switches the list to the site's Project page. Titled differently on purpose,
		// the site also has a real genre called "Project" which only filters the normal library
		return (listOf(MangaTag(title = "★ Halaman Project (abaikan filter lain)", key = PROJECT_KEY, source = source)) + genres).toSet()
	}

	/** Failures come back as HTTP 200 with success = false */
	private fun okhttp3.Response.parseData(): JSONObject {
		val json = parseJson()
		val data = json.optJSONObject("data")
		if (!json.optBoolean("success", false) || data == null) {
			throw ParseException(json.getStringOrNull("message") ?: "Request failed", "https://$domain")
		}
		return data
	}

	private fun parseDate(value: String?): Long {
		if (value.isNullOrBlank()) return 0L
		return runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(0L)
	}

	private companion object {

		const val PAGE_SIZE = 24
		const val PROJECT_KEY = "__project__"

		val ADULT_GENRES = setOf("adult", "smut", "loli", "shotacon", "incest", "sexual violence")
		val SUGGESTIVE_GENRES = setOf("ecchi", "mature")
	}
}
