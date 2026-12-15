package org.koitharu.kotatsu.parsers.site.mangareader.id

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.HttpStatusException
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParserAuthProvider
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.exception.ParseException
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.*
import java.util.*

@MangaSourceParser("WESTMANGA", "WestManga", "id")
internal class WestmangaParser(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.WESTMANGA, pageSize = 20),
	MangaParserAuthProvider {

	// The API moved from data.mantweh.online onto the site's own domain.
	override val configKeyDomain = ConfigKey.Domain("v1.westmanga.my", "v1.westmanga.top")

	private var genresCache: Set<MangaTag>? = null
	private val mutex = Mutex()

	private val visitTokenMutex = Mutex()
	private var visitToken: String? = null
	private var visitTokenExpiresAt = 0L
	private var visitTokenUses = 0

	// The site's own login, read from the WebView's localStorage (log in once through the in-app browser)
	private val bearerMutex = Mutex()
	private var bearerToken: String? = null
	private var bearerName: String? = null
	private var bearerCheckedAt = 0L

	// Spaces out every request to the API, whichever way it is sent. Bursts are what gets the IP blocked.
	private val throttleMutex = Mutex()
	private var lastRequestAt = 0L

	// Set when Cloudflare answered with its "you have been blocked" page: nothing is sent until it passes,
	// since every extra request while blocked only prolongs the block.
	@Volatile
	private var blockedUntil = 0L

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
		// A whole library checked in the background is exactly the kind of burst that gets blocked
		keys.add(ConfigKey.DisableUpdateChecking(defaultValue = true))
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
		SortOrder.NEWEST,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isSearchSupported = true,
		)

	// The login button in the source's settings opens this page in the in-app browser. The site keeps the
	// session in localStorage, which is what isAuthorized() looks for when the user comes back.
	override val authUrl: String
		get() = "https://$domain/auth/login"

	override suspend fun isAuthorized(): Boolean = getBearerToken(force = true) != null

	override suspend fun getUsername(): String {
		getBearerToken(force = true)
		return bearerName ?: source.title
	}

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchGenres(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
		),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = "https://$domain/api/contents".toHttpUrl().newBuilder().apply {
			if (!filter.query.isNullOrEmpty()) {
				addQueryParameter("q", filter.query)
			}
			addQueryParameter("page", page.toString())
			addQueryParameter("per_page", "20")
			addQueryParameter("type", "Comic")

			addQueryParameter(
				"orderBy",
				when (order) {
					SortOrder.POPULARITY -> "Popular"
					SortOrder.ALPHABETICAL -> "Az"
					SortOrder.NEWEST -> "Added"
					else -> "Update"
				},
			)

			filter.tags.forEach { tag ->
				addQueryParameter("genre[]", tag.key)
			}

			filter.states.oneOrThrowIfMany()?.let {
				addQueryParameter("status", when (it) {
					MangaState.ONGOING -> "Ongoing"
					MangaState.FINISHED -> "Completed"
					MangaState.PAUSED -> "Hiatus"
					else -> return@let
				})
			}

			filter.types.oneOrThrowIfMany()?.let {
				addQueryParameter("country", when (it) {
					ContentType.MANGA -> "JP"
					ContentType.MANHWA -> "KR"
					ContentType.MANHUA -> "CN"
					else -> return@let
				})
			}
		}.build()

		val response = apiGet(url)
		val mangaArray = response.optJSONArray("data") ?: return emptyList()

		return mangaArray.mapJSON { jo ->
			val slug = jo.getString("slug")
			Manga(
				id = generateUid(slug),
				title = jo.getString("title"),
				altTitles = emptySet(),
				url = "/manga/$slug/",
				publicUrl = "https://$domain/comic/$slug",
				rating = RATING_UNKNOWN,
				contentRating = null,
				coverUrl = jo.getStringOrNull("cover")?.toAbsoluteUrl(domain),
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
			)
		}
	}

	// A shared link has the site's /comic/<slug>, where a saved title keeps /manga/<slug>/
	override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
		if (link.pathSegments.firstOrNull() != "comic") return null
		val slug = link.pathSegments.getOrNull(1)?.nullIfEmpty() ?: return null
		return resolver.resolveManga(this, url = "/manga/$slug/", id = generateUid(slug))
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val slug = manga.url.removeSurrounding("/manga/", "/")
		val url = "https://$domain/api/comic/$slug".toHttpUrl()

		val response = apiGet(url)
		val data = response.getJSONObject("data")

		val tags = buildSet {
			when (data.getStringOrNull("country_id") ?: data.getStringOrNull("country")) {
				"JP" -> add(MangaTag("Manga", "manga", source))
				"CN" -> add(MangaTag("Manhua", "manhua", source))
				"KR" -> add(MangaTag("Manhwa", "manhwa", source))
			}
			if (data.optBoolean("color", false)) {
				add(MangaTag("Colored", "colored", source))
			}
			data.optJSONArray("genres")?.let { genres ->
				for (i in 0 until genres.length()) {
					val genre = genres.getJSONObject(i)
					add(MangaTag(
						title = genre.getString("name").toTitleCase(Locale.ROOT),
						key = genre.getInt("id").toString(),
						source = source,
					))
				}
			}
		}

		val description = buildString {
			data.getStringOrNull("sinopsis")?.let { synopsis ->
				append(org.jsoup.Jsoup.parseBodyFragment(synopsis).wholeText().trim())
			}
			data.getStringOrNull("alternative_name")?.let { alt ->
				append("\n\nAlternative Name: ")
				append(alt.trim())
			}
		}

		val state = when (data.getStringOrNull("status")?.lowercase(Locale.ROOT)) {
			"ongoing" -> MangaState.ONGOING
			"completed" -> MangaState.FINISHED
			"hiatus" -> MangaState.PAUSED
			else -> null
		}

		val chapters = data.optJSONArray("chapters")?.mapJSON { chapterObj ->
			val chapterSlug = chapterObj.getString("slug")
			val updatedAt = chapterObj.optJSONObject("updated_at")?.getLongOrDefault("time", 0L)
				?: chapterObj.getLongOrDefault("updated_at", 0L)
			MangaChapter(
				id = generateUid(chapterSlug),
				url = "/$chapterSlug/",
				title = "Chapter ${chapterObj.getString("number")}",
				number = chapterObj.getString("number").toFloatOrNull() ?: 0f,
				volume = 0,
				branch = null,
				uploadDate = updatedAt * 1000,
				scanlator = null,
				source = source,
			)
		} ?: emptyList()

		return manga.copy(
			title = data.getString("title"),
			coverUrl = data.getStringOrNull("cover")?.toAbsoluteUrl(domain) ?: manga.coverUrl,
			tags = tags,
			authors = setOfNotNull(data.getStringOrNull("author")),
			description = description.takeIf { it.isNotEmpty() },
			state = state,
			chapters = chapters.reversed(),
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val slug = chapter.url.removeSurrounding("/", "/")
		val url = "https://$domain/api/v/$slug".toHttpUrl()

		val response = apiGet(url)
		val images = response.optJSONObject("data")?.getJSONArray("images")
			?: response.getJSONArray("images")

		val pages = ArrayList<MangaPage>(images.length())
		for (i in 0 until images.length()) {
			val imageUrl = images.getString(i).toAbsoluteUrl(domain)
			pages.add(
				MangaPage(
					id = generateUid(imageUrl),
					url = imageUrl,
					preview = null,
					source = source,
				)
			)
		}
		return pages
	}

	private suspend fun fetchGenres(): Set<MangaTag> = mutex.withLock {
		genresCache?.let { return@withLock it }

		// The filter list is optional: a failed request here must not take the whole list screen down with it,
		// and a failure is not cached so the next open tries again.
		val response = runCatchingCancellable {
			apiGet("https://$domain/api/contents/genres".toHttpUrl(), withLogin = false)
		}.getOrNull() ?: return@withLock emptySet()
		val genresArray = response.optJSONArray("data") ?: return@withLock emptySet()

		val genres = genresArray.mapJSONToSet { genreObj ->
			MangaTag(
				title = genreObj.getString("name").toTitleCase(Locale.ROOT),
				key = genreObj.getInt("id").toString(),
				source = source,
			)
		}

		genresCache = genres
		return@withLock genres
	}

	/**
	 * One entry point for every API call.
	 *
	 * 1. A plain request with the visit token. This is what the working Komikku source does, and it costs
	 *    a fraction of a WebView load.
	 * 2. A token answers a limited number of requests and then gets 429 until it expires, and a stale one
	 *    gets 403. Either way a fresh token is fetched and the request goes out once more.
	 * 3. Only if that is still 403 (Cloudflare turning the plain client away) is the request handed to a
	 *    WebView, as a last resort.
	 */
	private suspend fun apiGet(url: HttpUrl, withLogin: Boolean = true): JSONObject {
		val bearer = if (withLogin) getBearerToken() else null
		return try {
			apiGetWith(url, bearer)
		} catch (e: HttpStatusException) {
			if (bearer == null || e.statusCode != 401) throw e
			// The saved login has expired: carry on as a guest rather than fail every request
			invalidateBearerToken()
			apiGetWith(url, null)
		}
	}

	private suspend fun apiGetWith(url: HttpUrl, bearer: String?): JSONObject {
		checkNotBlocked(url)
		val token = getVisitToken()
		try {
			return directGet(url, token, bearer)
		} catch (e: HttpStatusException) {
			if (e.statusCode != 403 && e.statusCode != 429) throw e
		}
		val fresh = getVisitToken(stale = token)
		try {
			return directGet(url, fresh, bearer)
		} catch (e: HttpStatusException) {
			if (e.statusCode != 403) throw e
		}
		return browserGet(url, fresh, bearer)
	}

	private suspend fun directGet(url: HttpUrl, token: String?, bearer: String?): JSONObject {
		throttle()
		return webClient.httpGet(url, createApiHeaders(token, bearer)).parseJson()
	}

	/**
	 * Runs the request from a small page of the site (robots.txt) in a WebView, to avoid loading the whole
	 * app and its ads.
	 */
	private suspend fun browserGet(url: HttpUrl, token: String?, bearer: String?): JSONObject {
		checkNotBlocked(url)
		throttle()
		val target = url.toString()
		val script = BROWSER_FETCH_SCRIPT
			.replace("%HOST%", JSONObject.quote(url.host))
			.replace("%URL%", JSONObject.quote(target))
			.replace("%TOKEN%", JSONObject.quote(token.orEmpty()))
			.replace("%BEARER%", JSONObject.quote(bearer.orEmpty()))
		val raw = context.evaluateJs("https://$domain/robots.txt", script, BROWSER_TIMEOUT_MS)
			?: throw ParseException("The site did not answer in time", target)
		// A string from a WebView arrives JSON-quoted
		val result = JSONObject(JSONTokener(raw).nextValue() as? String ?: raw)
		val status = result.getInt("status")
		val body = result.optString("body")
		if (status != 200) {
			if (isBlockPage(body)) {
				blockedUntil = System.currentTimeMillis() + BLOCK_COOLDOWN_MS
				throw ParseException(BLOCKED_MESSAGE, target)
			}
			if (status == 0) throw ParseException("The WebView request failed: $body", target)
			throw HttpStatusException("HTTP $status", status, target)
		}
		return try {
			JSONObject(body)
		} catch (e: org.json.JSONException) {
			if (isBlockPage(body)) {
				blockedUntil = System.currentTimeMillis() + BLOCK_COOLDOWN_MS
				throw ParseException(BLOCKED_MESSAGE, target)
			}
			throw ParseException("The site did not return JSON", target, e)
		}
	}

	/**
	* The login token the site keeps in localStorage after the user signs in (in the in-app browser).
	* Read through a small page of the site, since the WebView shares its storage with that browser.
	* A found token is reused for a while; when there is none, it is looked for again now and then,
	* so logging in later takes effect without restarting the app.
	*/
	private suspend fun getBearerToken(force: Boolean = false): String? = bearerMutex.withLock {
		val now = System.currentTimeMillis()
		val ttl = if (bearerToken != null) BEARER_CACHE_MS else BEARER_RECHECK_MS
		if (!force && bearerCheckedAt != 0L && now - bearerCheckedAt < ttl) return@withLock bearerToken
		if (now < blockedUntil) return@withLock bearerToken
		val found = runCatchingCancellable {
			val script = BEARER_SCRIPT.replace("%HOST%", JSONObject.quote(domain))
			val raw = context.evaluateJs("https://$domain/robots.txt", script, BEARER_TIMEOUT_MS)
				?: return@runCatchingCancellable null
			JSONObject(JSONTokener(raw).nextValue() as? String ?: raw)
		}.getOrNull()
		bearerToken = found?.optString("token")?.takeIf { it.isNotBlank() }
		bearerName = found?.optString("name")?.takeIf { it.isNotBlank() }
		bearerCheckedAt = System.currentTimeMillis()
		return@withLock bearerToken
	}

	private suspend fun invalidateBearerToken() = bearerMutex.withLock {
		bearerToken = null
		bearerCheckedAt = System.currentTimeMillis()
	}

	private fun isBlockPage(body: String): Boolean =
		body.contains("you have been blocked", ignoreCase = true) ||
			body.contains("Attention Required", ignoreCase = true)

	private fun checkNotBlocked(url: HttpUrl) {
		if (System.currentTimeMillis() < blockedUntil) {
			throw ParseException(BLOCKED_MESSAGE, url.toString())
		}
	}

	private suspend fun throttle() = throttleMutex.withLock {
		val wait = lastRequestAt + MIN_REQUEST_INTERVAL_MS - System.currentTimeMillis()
		if (wait > 0) delay(wait)
		lastRequestAt = System.currentTimeMillis()
	}

	/**
	 * [stale] is the token that was just rejected: it is never handed out again, even if it has not
	 * expired yet. Every token handed out counts toward [VISIT_TOKEN_MAX_USES], so it is replaced before
	 * the site starts answering 429.
	 */
	private suspend fun getVisitToken(stale: String? = null): String? = visitTokenMutex.withLock {
		val now = System.currentTimeMillis()
		val current = visitToken
		if (current != null && current != stale &&
			now < visitTokenExpiresAt - VISIT_TOKEN_MARGIN_MS &&
			visitTokenUses < VISIT_TOKEN_MAX_USES
		) {
			visitTokenUses++
			return@withLock current
		}
		val response = runCatchingCancellable {
			directGet("https://$domain/api/visit-token".toHttpUrl(), null, null)
		}.getOrNull()
		val token = response?.takeIf { it.optBoolean("status") }?.getStringOrNull("token")
		if (token != null) {
			visitToken = token
			visitTokenUses = 1
			visitTokenExpiresAt = response.optLong("expires_at").takeIf { it > 0L }?.times(1000L)
				?: (now + VISIT_TOKEN_DEFAULT_TTL_MS)
		} else {
			// Never keep handing out a token that was rejected or used up
			visitToken = null
			visitTokenUses = 0
			visitTokenExpiresAt = 0L
		}
		return@withLock visitToken
	}

	private fun createApiHeaders(token: String?, bearer: String?): Headers = Headers.Builder()
		.add("User-Agent", config[userAgentKey])
		.add("Referer", "https://$domain/")
		.add("Origin", "https://$domain")
		.add("Accept", "application/json")
		.add("X-Requested-With", "XMLHttpRequest")
		.apply { token?.let { add("X-WM-Visit", it) } }
		.apply { bearer?.let { add("Authorization", "Bearer $it") } }
		.build()

	private companion object {

		const val VISIT_TOKEN_MARGIN_MS = 5 * 60 * 1000L
		const val VISIT_TOKEN_DEFAULT_TTL_MS = 60 * 60 * 1000L

		// The site lets a token through for about 40 API requests, then answers 429 until it expires
		const val VISIT_TOKEN_MAX_USES = 35

		const val MIN_REQUEST_INTERVAL_MS = 600L
		const val BROWSER_TIMEOUT_MS = 30_000L
		const val BLOCK_COOLDOWN_MS = 2 * 60 * 1000L

		const val BEARER_CACHE_MS = 10 * 60 * 1000L
		const val BEARER_RECHECK_MS = 5 * 60 * 1000L
		const val BEARER_TIMEOUT_MS = 10_000L

		// Same storage key and layout the site's own app uses; "accsessToken" is the site's spelling.
		const val BEARER_SCRIPT = """
			(() => {
				if (location.hostname !== %HOST%) return null;
				let token = '';
				let name = '';
				try {
					const raw = localStorage.getItem('global-app-storage');
					const session = raw ? JSON.parse(raw).state.session : null;
					token = (session && session.accsessToken) || '';
					const user = session && (session.user || session.profile);
					name = (user && (user.name || user.username || user.email)) || '';
				} catch (e) {}
				return JSON.stringify({ token: token, name: name });
			})()
		"""

		const val BLOCKED_MESSAGE =
			"Diblokir Cloudflare (WAF) oleh westmanga. Tunggu beberapa menit, atau ganti jaringan/IP, lalu coba lagi."

		// Runs when the page has loaded, and repeatedly after that until it returns something. A synchronous
		// request answers on that first run, where an asynchronous one would wait for the next round of polling.
		// The host check skips the blank page the WebView shows before the site has loaded.
		const val BROWSER_FETCH_SCRIPT = """
			(() => {
				if (location.hostname !== %HOST%) return null;
				if (window.__wmResult) return window.__wmResult;
				const request = new XMLHttpRequest();
				let result;
				try {
					request.open('GET', %URL%, false);
					request.setRequestHeader('Accept', 'application/json');
					request.setRequestHeader('X-Requested-With', 'XMLHttpRequest');
					const token = %TOKEN%;
					if (token) request.setRequestHeader('X-WM-Visit', token);
					const bearer = %BEARER%;
					if (bearer) request.setRequestHeader('Authorization', 'Bearer ' + bearer);
					request.send();
					result = { status: request.status, body: request.responseText };
				} catch (e) {
					result = { status: 0, body: String(e) };
				}
				window.__wmResult = JSON.stringify(result);
				return window.__wmResult;
			})()
		"""
	}
}
