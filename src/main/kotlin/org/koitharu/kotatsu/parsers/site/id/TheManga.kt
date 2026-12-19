package org.koitharu.kotatsu.parsers.site.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import java.time.Instant
import java.util.*

@MangaSourceParser("THEMANGA", "TheManga", "id")
internal class TheManga(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.THEMANGA, 24) {

	override val configKeyDomain = ConfigKey.Domain("themanga.site")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.POPULARITY,
		SortOrder.UPDATED,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
			isAuthorSearchSupported = true,
			isYearSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = genres.map { (title, key) -> MangaTag(title = title, key = key, source = source) }.toSet(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
	)

	// ============================== List ==============================

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = if (filter.isEmpty()) {
			// Popular / Latest (home with sort)
			"https://$domain/".toHttpUrl().newBuilder().apply {
				addQueryParameter("q", "")
				addQueryParameter(
					"sort",
					when (order) {
						SortOrder.UPDATED -> "latest_update"
						else -> "popular"
					},
				)
				addQueryParameter("page", page.toString())
			}.build()
		} else {
			// Search / filters (/explore)
			"https://$domain/explore".toHttpUrl().newBuilder().apply {
				addQueryParameter("q", filter.query.orEmpty())
				addQueryParameter("page", page.toString())
				filter.tags.firstOrNull()?.let { addQueryParameter("genre", it.key) }
				filter.states.firstOrNull()?.let {
					when (it) {
						MangaState.ONGOING -> addQueryParameter("status", "ongoing")
						MangaState.FINISHED -> addQueryParameter("status", "completed")
						else -> {}
					}
				}
				if (filter.year != YEAR_UNKNOWN) addQueryParameter("year", filter.year.toString())
				filter.author?.takeIf { it.isNotBlank() }?.let { addQueryParameter("author", it) }
			}.build()
		}
		return parseMangaList(webClient.httpGet(url).parseHtml())
	}

	private fun parseMangaList(doc: Document): List<Manga> = doc.select("a.card, a.manga-card").mapNotNull { a ->
		val title = a.selectFirst(".card-title")?.text()?.trim().takeUnless { it.isNullOrEmpty() }
			?: return@mapNotNull null
		val href = a.attrAsRelativeUrl("href")
		Manga(
			id = generateUid(href),
			title = title,
			altTitles = emptySet(),
			url = href,
			publicUrl = href.toAbsoluteUrl(domain),
			rating = RATING_UNKNOWN,
			contentRating = null,
			coverUrl = a.selectFirst("img")?.src(),
			tags = emptySet(),
			state = null,
			authors = emptySet(),
			source = source,
		)
	}

	// ============================= Details =============================

	override suspend fun getDetails(manga: Manga): Manga {
		// ?all=1 -> site returns the full chapter list on one page
		val url = manga.url.toAbsoluteUrl(domain).toHttpUrl().newBuilder()
			.addQueryParameter("all", "1")
			.build()
		val doc = webClient.httpGet(url).parseHtml()

		val title = doc.selectFirst(".hero-title")?.text()?.trim() ?: manga.title
		val author = doc.meta("Author")
		val artist = doc.meta("Artist")
		val type = doc.meta("Type")

		val tags = doc.select(".meta-pill-row .meta-pill").map { it.text().trim() }
			.plus(listOfNotNull(type?.takeIf { it.isNotBlank() }))
			.filter { it.isNotEmpty() }
			.map { MangaTag(title = it, key = it.lowercase().replace(' ', '-'), source = source) }
			.toSet()

		val state = when (doc.selectFirst(".hero-status-badge")?.text()?.trim()?.lowercase()) {
			"ongoing" -> MangaState.ONGOING
			"completed" -> MangaState.FINISHED
			else -> null
		}

		val tagKeys = tags.map { it.key }
		val contentRating = when {
			tagKeys.any { it in ADULT_TAGS } -> ContentRating.ADULT
			tagKeys.any { it in SUGGESTIVE_TAGS } -> ContentRating.SUGGESTIVE
			else -> ContentRating.SAFE
		}

		return manga.copy(
			title = title,
			description = doc.selectFirst(".synopsis-text")?.text(),
			coverUrl = doc.selectFirst(".hero-cover img")?.src() ?: manga.coverUrl,
			authors = setOfNotNull(author, artist).filter { it.isNotBlank() }.toSet(),
			tags = tags,
			state = state,
			contentRating = contentRating,
			chapters = parseChapters(doc),
		)
	}

	private fun parseChapters(doc: Document): List<MangaChapter> {
		// Site lists newest first; Kotatsu wants oldest first
		return doc.select(".chapter-row").mapChapters(reversed = true) { i, row ->
			val href = row.attrAsRelativeUrlOrNull("data-href") ?: return@mapChapters null
			MangaChapter(
				id = generateUid(href),
				title = row.selectFirst(".chapter-title")?.text()?.trim(),
				number = i + 1f,
				volume = 0,
				url = href,
				scanlator = null,
				uploadDate = parseDate(row.selectFirst("[data-local-time]")?.attr("data-local-time")),
				branch = null,
				source = source,
			)
		}
	}

	private fun parseDate(value: String?): Long {
		if (value.isNullOrBlank()) return 0L
		return runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(0L)
	}

	// ============================== Pages ==============================

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("img.page-img").mapNotNull { img ->
			val url = img.src() ?: return@mapNotNull null
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	// ============================== Utils ==============================

	private fun Document.meta(label: String): String? =
		selectFirst(".meta-item-label:matchesOwn(^$label$) + .meta-item-value")?.text()?.trim()

	private companion object {

		val ADULT_TAGS = setOf("adult", "smut", "loli", "shotacon", "incest", "sexual-violence")
		val SUGGESTIVE_TAGS = setOf("ecchi", "mature")

		val genres = listOf(
		"4-Koma" to "4-koma",
		"Action" to "action",
		"Adult" to "adult",
		"Adventure" to "adventure",
		"Aliens" to "aliens",
		"Animals" to "animals",
		"Anthology" to "anthology",
		"Comedy" to "comedy",
		"Cooking" to "cooking",
		"Crime" to "crime",
		"Crossdressing" to "crossdressing",
		"Delinquents" to "delinquents",
		"Demon" to "demon",
		"Demons" to "demons",
		"Drama" to "drama",
		"Ecchi" to "ecchi",
		"Fantasy" to "fantasy",
		"Game" to "game",
		"Gender Bender" to "gender-bender",
		"Genderswap" to "genderswap",
		"Ghosts" to "ghosts",
		"Gore" to "gore",
		"Gyaru" to "gyaru",
		"Harem" to "harem",
		"Historical" to "historical",
		"Horror" to "horror",
		"Incest" to "incest",
		"Isekai" to "isekai",
		"Josei" to "josei",
		"Loli" to "loli",
		"Mafia" to "mafia",
		"Magic" to "magic",
		"Magical Girls" to "magical-girls",
		"Martial Art" to "martial-art",
		"Martial Arts" to "martial-arts",
		"Mature" to "mature",
		"Mecha" to "mecha",
		"Medical" to "medical",
		"Military" to "military",
		"Monster" to "monster",
		"Monster Girls" to "monster-girls",
		"Monsters" to "monsters",
		"Music" to "music",
		"Mystery" to "mystery",
		"Ninja" to "ninja",
		"Office Workers" to "office-workers",
		"Oneshot" to "oneshot",
		"Philosophical" to "philosophical",
		"Police" to "police",
		"Psychological" to "psychological",
		"Regression" to "regression",
		"Reincarnation" to "reincarnation",
		"Reverse Harem" to "reverse-harem",
		"Romance" to "romance",
		"Samurai" to "samurai",
		"School" to "school",
		"School Life" to "school-life",
		"Sci-Fi" to "sci-fi",
		"Seinen" to "seinen",
		"Sexual Violence" to "sexual-violence",
		"Shotacon" to "shotacon",
		"Shoujo" to "shoujo",
		"Shoujo Ai" to "shoujo-ai",
		"Shounen" to "shounen",
		"Slice of Life" to "slice-of-life",
		"Smut" to "smut",
		"Sports" to "sports",
		"Super Power" to "super-power",
		"Supernatural" to "supernatural",
		"Survival" to "survival",
		"Suspense" to "suspense",
		"System" to "system",
		"Thriller" to "thriller",
		"Time Travel" to "time-travel",
		"Tragedy" to "tragedy",
		"Urban" to "urban",
		"Vampire" to "vampire",
		"Video Games" to "video-games",
		"Villainess" to "villainess",
		"Virtual Reality" to "virtual-reality",
		"Web Comic" to "web-comic",
		"Webtoons" to "webtoons",
		"Yuri" to "yuri",
		"Zombies" to "zombies",
		)
	}
}
