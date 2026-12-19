package org.koitharu.kotatsu.parsers.site.id

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.time.Instant
import java.time.OffsetDateTime
import java.util.EnumSet

/**
 * MG Komik moved to a new site (one.mgkomik.to): the list now comes from a JSON endpoint
 * (/api/browse -> {html, page, pages}) and the whole page markup changed.
 */
@MangaSourceParser("MGKOMIK", "MgKomik", "id")
internal class Mgkomik(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MGKOMIK, 20) {

	override val configKeyDomain = ConfigKey.Domain("one.mgkomik.to")

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.RATING,
		SortOrder.NEWEST,
		SortOrder.ALPHABETICAL,
		SortOrder.ALPHABETICAL_DESC,
		SortOrder.RELEVANCE,
		// Kotatsu has no "most viewed" / "most chapters" sort, so these two reuse spare slots:
		SortOrder.POPULARITY_MONTH, // = "Paling Dilihat"
		SortOrder.POPULARITY_YEAR, // = "Chapter Terbanyak"
	)

	override val filterCapabilities = MangaListFilterCapabilities(
		isSearchSupported = true,
		isSearchWithFiltersSupported = true,
		isMultipleTagsSupported = true,
		isTagsExclusionSupported = true,
		isYearSupported = true,
	)

	private val availableTags = suspendLazy(soft = true, initializer = ::fetchTags)

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
		keys.add(ConfigKey.InterceptCloudflare(defaultValue = true))
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.set("Accept-Language", "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7")
		.set("Referer", "https://$domain/")
		.build()

	private val apiHeaders: Headers
		get() = Headers.Builder()
			.add("Accept", "application/json, text/plain, */*")
			.add("X-Requested-With", "XMLHttpRequest")
			.build()

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = availableTags.get(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
			ContentType.OTHER, // shown as "Other" = the site's Project filter
		),
	)

	// ============================== List ==============================

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = "https://$domain/api/browse".toHttpUrl().newBuilder().apply {
			mapOrder(order)?.let { addQueryParameter("order", it) }
			filter.query?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("q", it) }
			filter.types.forEach {
				when (it) {
					ContentType.MANGA -> addQueryParameter("types[]", "manga")
					ContentType.MANHWA -> addQueryParameter("types[]", "manhwa")
					ContentType.MANHUA -> addQueryParameter("types[]", "manhua")
					ContentType.OTHER -> addQueryParameter("tag", "project")
					else -> {}
				}
			}
			filter.states.firstOrNull()?.let {
				when (it) {
					MangaState.ONGOING -> addQueryParameter("status", "ongoing")
					MangaState.FINISHED -> addQueryParameter("status", "completed")
					MangaState.PAUSED -> addQueryParameter("status", "hiatus")
					else -> {}
				}
			}
			if (filter.year != YEAR_UNKNOWN) addQueryParameter("year", filter.year.toString())
			filter.tags.forEach { addQueryParameter("genres[]", it.key) }
			filter.tagsExclude.forEach { addQueryParameter("exclude[]", it.key) }
			addQueryParameter("page", page.toString())
		}.build()

		val json = webClient.httpGet(url, apiHeaders).parseJson()
		val html = json.optString("html")
		if (html.isEmpty()) return emptyList()
		return Jsoup.parseBodyFragment(html, "https://$domain/")
			.select("article.card")
			.mapNotNull(::mangaFromCard)
	}

	private fun mangaFromCard(card: Element): Manga? {
		val cover = card.selectFirst("a.card-cover") ?: return null
		val href = cover.attr("href").takeIf { it.isNotEmpty() }?.toRelativeUrl(domain) ?: return null
		val title = card.selectFirst(".card-title")?.textOrNull() ?: return null
		return Manga(
			id = generateUid(href),
			url = href,
			publicUrl = href.toAbsoluteUrl(domain),
			title = title,
			altTitles = emptySet(),
			coverUrl = cover.selectFirst("img")?.attrAsAbsoluteUrlOrNull("src"),
			rating = RATING_UNKNOWN,
			contentRating = sourceContentRating,
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	// ============================= Details =============================

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val title = doc.selectFirst("h1.d-title")?.textOrNull()
			?: throw ParseException("Cannot find manga title", doc.location())

		val info = doc.select("dl.info-table > div").associate { row ->
			row.selectFirst("dt")?.text().orEmpty() to
				row.selectFirst("dd")?.text()?.takeUnless { it == "-" || it.isEmpty() }
		}

		val tags = doc.select(".d-genres a.chip").mapNotNullTo(LinkedHashSet()) { chip ->
			val name = chip.textOrNull()?.trim() ?: return@mapNotNullTo null
			MangaTag(title = name, key = name.lowercase().replace(' ', '-'), source = source)
		}

		val state = when (doc.selectFirst(".d-badges [class*=st-txt-]")?.text()?.trim()?.lowercase()) {
			"ongoing" -> MangaState.ONGOING
			"completed" -> MangaState.FINISHED
			"hiatus" -> MangaState.PAUSED
			else -> null
		}

		// rating is out of 5
		val rating = doc.selectFirst("#rateAvg")?.text()?.toFloatOrNull()
			?.takeIf { it > 0f }?.let { (it / 5f).coerceIn(0f, 1f) } ?: RATING_UNKNOWN

		val chapters = doc.select("#chList > li").mapNotNull { item ->
			val link = item.selectFirst("a") ?: return@mapNotNull null
			val href = link.attr("href").takeIf { it.isNotEmpty() }?.toRelativeUrl(domain)
				?: return@mapNotNull null
			MangaChapter(
				id = generateUid(href),
				title = link.selectFirst(".ch-name")?.textOrNull(),
				number = item.attr("data-n").toFloatOrNull() ?: 0f,
				volume = 0,
				url = href,
				scanlator = null,
				uploadDate = parseDate(link.selectFirst("time")?.attr("datetime")),
				branch = null,
				source = source,
			)
		}.sortedBy { it.number } // Kotatsu wants oldest first

		if (chapters.isEmpty()) {
			throw ParseException("Cannot find chapter list", doc.location())
		}

		return manga.copy(
			title = title,
			altTitles = doc.select(".info-alts li").mapNotNullTo(LinkedHashSet()) { it.textOrNull() },
			coverUrl = doc.selectFirst("#dCover")?.attrAsAbsoluteUrlOrNull("src") ?: manga.coverUrl,
			authors = setOfNotNull(info["Author"], info["Artist"]),
			description = doc.selectFirst(".info-syn .syn-body")?.textOrNull(),
			tags = tags,
			state = state,
			rating = rating,
			chapters = chapters,
		)
	}

	override suspend fun getRelatedManga(seed: Manga): List<Manga> {
		val doc = webClient.httpGet(seed.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("[data-dpane=mirip] article.card").mapNotNull(::mangaFromCard)
	}

	// ============================== Pages ==============================

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		val pages = doc.select("figure.rd-page img").mapNotNull { img ->
			val src = img.attrAsAbsoluteUrlOrNull("src") ?: img.src() ?: return@mapNotNull null
			MangaPage(
				id = generateUid(src),
				url = src,
				preview = null,
				source = source,
			)
		}
		if (pages.isEmpty()) {
			throw ParseException("Cannot find chapter pages", doc.location())
		}
		return pages
	}

	// ============================== Utils ==============================

	private suspend fun fetchTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain/search/").parseHtml()
		val tags = doc.select("#genrePick button[data-g]").mapNotNullTo(LinkedHashSet()) { button ->
			val key = button.attr("data-g").takeIf { it.isNotEmpty() } ?: return@mapNotNullTo null
			val title = button.ownText().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNullTo null
			MangaTag(title = title, key = key, source = source)
		}
		if (tags.isEmpty()) {
			throw ParseException("Cannot find genre list", doc.location())
		}
		return tags
	}

	/** null = "Relevan" (no order parameter) */
	private fun mapOrder(order: SortOrder): String? = when (order) {
		SortOrder.UPDATED, SortOrder.UPDATED_ASC -> "latest"
		SortOrder.POPULARITY, SortOrder.POPULARITY_ASC -> "trending"
		SortOrder.RATING, SortOrder.RATING_ASC -> "rating"
		SortOrder.NEWEST, SortOrder.NEWEST_ASC -> "new"
		SortOrder.ALPHABETICAL -> "alphabet"
		SortOrder.ALPHABETICAL_DESC -> "za"
		SortOrder.POPULARITY_MONTH -> "views"
		SortOrder.POPULARITY_YEAR -> "chapters"
		else -> null
	}

	private fun parseDate(value: String?): Long {
		if (value.isNullOrBlank()) return 0L
		return runCatching { Instant.parse(value).toEpochMilli() }
			.recoverCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }
			.getOrDefault(0L)
	}
}
