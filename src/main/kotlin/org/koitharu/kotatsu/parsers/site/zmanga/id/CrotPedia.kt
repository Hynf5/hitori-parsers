package org.koitharu.kotatsu.parsers.site.zmanga.id

import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParserAuthProvider
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.exception.AuthRequiredException
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import org.koitharu.kotatsu.parsers.site.zmanga.ZMangaParser
import org.koitharu.kotatsu.parsers.util.getCookies
import org.koitharu.kotatsu.parsers.util.parseHtml
import org.koitharu.kotatsu.parsers.util.toAbsoluteUrl

@MangaSourceParser("CROTPEDIA", "CrotPedia", "id", ContentType.HENTAI)
internal class CrotPedia(context: MangaLoaderContext) :
	ZMangaParser(context, MangaParserSource.CROTPEDIA, "crotpedia.net"),
	MangaParserAuthProvider {
	override val datePattern = "MMMM dd, yyyy"

	// ============================== Login ==============================
	override val authUrl: String
		get() = "https://$domain"

	override suspend fun isAuthorized(): Boolean =
		context.cookieJar.getCookies(domain).any { it.name.startsWith("wordpress_logged_in") }

	override suspend fun getUsername(): String {
		if (!isAuthorized()) throw AuthRequiredException(source)
		val name = runCatching {
			webClient.httpGet("/wp-admin/profile.php".toAbsoluteUrl(domain)).parseHtml()
				.selectFirst("input#user_login")?.attr("value")
		}.getOrNull()
		return name?.takeIf { it.isNotBlank() } ?: "CrotPedia"
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val pages = super.getPages(chapter)
		if (pages.isEmpty() && !isAuthorized()) throw AuthRequiredException(source)
		return pages
	}
}
