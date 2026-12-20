package org.koitharu.kotatsu.parsers.site.id

import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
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

@MangaSourceParser("KORONAXSCAN", "KoronaxScan", "id")
internal class KoronaxScan(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.KORONAXSCAN, PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("project.koronaxscan.my.id")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	private val apiHeaders: Headers
		get() = Headers.Builder()
			.add("Accept", "application/json, text/plain, */*")
			.add("X-Requested-With", "XMLHttpRequest")
			.build()

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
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
		availableTags = fetchEntries().flatMap { it.genres }.distinct().sorted()
			.map { MangaTag(title = it, key = it.lowercase(), source = source) }.toSet(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
		availableContentTypes = EnumSet.of(ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA),
	)

	// ============================== List ==============================

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		var list = fetchEntries()

		filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { q ->
			list = list.filter {
				it.title.contains(q, ignoreCase = true) || it.titleAlt?.contains(q, ignoreCase = true) == true
			}
		}
		if (filter.tags.isNotEmpty()) {
			val wanted = filter.tags.map { it.key }
			list = list.filter { e -> wanted.all { key -> e.genres.any { it.lowercase() == key } } }
		}
		if (filter.types.isNotEmpty()) {
			list = list.filter { e ->
				filter.types.any { t ->
					when (t) {
						ContentType.MANGA -> e.type == "manga"
						ContentType.MANHWA -> e.type == "manhwa"
						ContentType.MANHUA -> e.type == "manhua"
						else -> false
					}
				}
			}
		}
		if (filter.states.isNotEmpty()) {
			list = list.filter { e -> filter.states.any { it == e.state } }
		}

		list = when (order) {
			SortOrder.UPDATED -> list.sortedByDescending { it.latestChapterAt }
			SortOrder.ALPHABETICAL -> list.sortedBy { it.title.lowercase() }
			SortOrder.ALPHABETICAL_DESC -> list.sortedByDescending { it.title.lowercase() }
			else -> list.sortedByDescending { it.rating } // POPULARITY / RATING
		}

		return list.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE).map { it.toManga() }
	}

	// ============================= Details =============================

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.trimEnd('/').substringAfterLast('/')
		val data = webClient.httpGet("https://$API_DOMAIN/api/mangas/$slug", apiHeaders).parseJson()
			.optJSONObject("data") ?: throw ParseException("Manga not found", "https://$domain/detail/$slug")
		val entry = parseEntry(data)

		val chapters = data.optJSONArray("chapters").orEmptyObjects().mapNotNull { ch ->
			val number = ch.optDouble("chapter_number", Double.NaN).takeUnless { it.isNaN() }?.toFloat()
				?: return@mapNotNull null
			val numberText = number.toString().removeSuffix(".0")
			val href = "/reader/$slug/$numberText"
			MangaChapter(
				id = generateUid(href),
				title = if (ch.optBoolean("isPremium", false)) "🔒 Chapter $numberText" else "Chapter $numberText",
				number = number,
				volume = 0,
				url = href,
				scanlator = null,
				uploadDate = parseDate(ch.getStringOrNull("createdAt")),
				branch = null,
				source = source,
			)
		}.sortedBy { it.number } // oldest first

		val lowerGenres = entry.genres.map { it.lowercase() }
		val contentRating = when {
			lowerGenres.any { it in ADULT_GENRES } -> ContentRating.ADULT
			lowerGenres.any { it in SUGGESTIVE_GENRES } -> ContentRating.SUGGESTIVE
			else -> ContentRating.SAFE
		}

		return entry.toManga().copy(
			contentRating = contentRating,
			chapters = chapters,
		)
	}

	// ============================== Pages ==============================

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val path = chapter.url.removePrefix("/reader/")
		val slug = path.substringBefore('/')
		val number = path.substringAfter('/')
		val json = webClient.httpGet("https://$API_DOMAIN/api/mangas/$slug/chapter/$number", apiHeaders).parseJson()
		return json.optJSONArray("pages").orEmptyObjects().mapNotNull { page ->
			val url = page.getStringOrNull("image_url")?.toImageUrl() ?: return@mapNotNull null
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	// ============================== Utils ==============================

	private var cache: Pair<Long, List<Entry>>? = null

	/** Whole catalogue in one request; cached briefly so paging/filtering doesn't refetch it. */
	private suspend fun fetchEntries(): List<Entry> {
		cache?.let { (time, list) -> if (System.currentTimeMillis() - time < CACHE_MS) return list }
		val data = webClient.httpGet("https://$API_DOMAIN/api/mangas", apiHeaders).parseJson().optJSONArray("data")
			.orEmptyObjects()
		val list = data.map { parseEntry(it) }.filter { it.isListed }
		cache = System.currentTimeMillis() to list
		return list
	}

	private fun Entry.toManga(): Manga {
		val href = "/detail/$slug"
		return Manga(
			id = generateUid(href),
			title = title,
			altTitles = setOfNotNull(titleAlt?.trim()?.takeIf { it.isNotEmpty() }),
			url = href,
			publicUrl = href.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN, // scale of the site's rating is not known, used for sorting only
			contentRating = null,
			coverUrl = cover?.toImageUrl(),
			tags = genres.map { MangaTag(title = it, key = it.lowercase(), source = this@KoronaxScan.source) }.toSet(),
			state = state,
			authors = setOfNotNull(author, artist),
			description = description,
			source = source,
		)
	}

	/** Uploads stored on the API host come back as relative `/public/uploads/...` paths. */
	private fun String.toImageUrl() = if (startsWith("/")) "https://$API_DOMAIN$this" else this

	private fun parseDate(value: String?): Long {
		if (value.isNullOrBlank()) return 0L
		return runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(0L)
	}

	private fun JSONArray?.orEmptyObjects(): List<JSONObject> =
		if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

	private fun parseEntry(o: JSONObject): Entry {
		val chapters = o.optJSONArray("chapters").orEmptyObjects()
		return Entry(
			slug = o.getString("slug"),
			title = o.getString("title"),
			titleAlt = o.getStringOrNull("title_alt"),
			description = o.getStringOrNull("description")?.trim()?.takeIf { it.isNotEmpty() },
			cover = o.getStringOrNull("cover_image_url"),
			author = o.getStringOrNull("author")?.trim()?.takeIf { it.isNotEmpty() },
			artist = o.getStringOrNull("artist")?.trim()?.takeIf { it.isNotEmpty() },
			state = when (o.getStringOrNull("status")?.lowercase()) {
				"ongoing" -> MangaState.ONGOING
				"completed" -> MangaState.FINISHED
				"hiatus" -> MangaState.PAUSED
				else -> null
			},
			type = o.getStringOrNull("type")?.lowercase(),
			rating = o.opt("rating")?.toString()?.toFloatOrNull() ?: 0f,
			genres = o.optJSONArray("genres").orEmptyObjects().mapNotNull { it.getStringOrNull("name") },
			latestChapterAt = chapters.maxOfOrNull { parseDate(it.getStringOrNull("createdAt")) } ?: 0L,
			isListed = o.optBoolean("project", false) && (o.getStringOrNull("available") ?: "all") == "all",
		)
	}

	private companion object {

		const val PAGE_SIZE = 20
		const val API_DOMAIN = "asw.koronaxscan.my.id"
		const val CACHE_MS = 5 * 60 * 1000L

		val ADULT_GENRES = setOf("adult", "smut", "loli", "shotacon", "incest", "sexual violence")
		val SUGGESTIVE_GENRES = setOf("ecchi", "mature")
	}
}

private class Entry(
	val slug: String,
	val title: String,
	val titleAlt: String?,
	val description: String?,
	val cover: String?,
	val author: String?,
	val artist: String?,
	val state: MangaState?,
	val type: String?,
	val rating: Float,
	val genres: List<String>,
	val latestChapterAt: Long,
	val isListed: Boolean,
)
