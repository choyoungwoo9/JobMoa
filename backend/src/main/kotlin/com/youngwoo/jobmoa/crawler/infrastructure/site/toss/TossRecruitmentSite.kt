package com.youngwoo.jobmoa.crawler.infrastructure.site.toss

import com.youngwoo.jobmoa.crawler.domain.model.*
import com.youngwoo.jobmoa.crawler.domain.port.*
import com.microsoft.playwright.TimeoutError
import org.springframework.stereotype.Component
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.*

/** 토스 통합 포털의 묶음 공고를 실제 계열사별 포지션으로 펼쳐 수집한다. */
@Component
class TossRecruitmentSite : RecruitmentSite {
    override val definition = SourceDefinition("toss", "토스", "https://toss.im/career/jobs")
    // The career page now fetches the position after hydration; its SSR query cache no longer contains the detail.
    override val extractBeforeDetailNavigation = true
    private val jobApi = "https://api-public.toss.im/api/v3/ipd-eggnog/career/jobs"

    override fun discover(browser: BrowserPage, emit: (DiscoveredPosting) -> Unit) {
        browser.navigate(definition.listingUrl)
        val response = browser.evaluate("""async () => {
            const r = await fetch('https://api-public.toss.im/api/v3/ipd-eggnog/career/job-groups');
            if (!r.ok) throw new Error('토스 목록 HTTP ' + r.status);
            return await r.json();
        }""") as? Map<*, *> ?: error("토스 목록 응답이 올바르지 않습니다.")
        check(response["resultType"] == "SUCCESS") { "토스 목록 조회 실패: ${response["error"]}" }
        val groups = response["success"] as? List<*> ?: error("토스 공고 묶음이 없습니다.")
        val seen = mutableSetOf<String>()
        groups.forEach { group ->
            val jobs = (group as? Map<*, *>)?.get("jobs") as? List<*> ?: error("토스 개별 포지션 목록이 없습니다.")
            jobs.forEach jobLoop@ { raw ->
                val job = raw as? Map<*, *> ?: error("토스 포지션 응답 형식 변경")
                val id = (job["id"] as? Number)?.toLong()?.toString() ?: error("토스 포지션 ID 누락")
                if (!seen.add(id)) return@jobLoop
                val metadata = (job["metadata"] as? List<*>)?.mapNotNull { value ->
                    (value as? Map<*, *>)?.let { (it["id"] as? Number)?.toLong()?.toString().orEmpty() to it["value"] }
                }?.toMap() ?: error("토스 직무 메타데이터 누락")
                if (job["internal_job_id"] == null || metadata["5038345003"] == true || metadata["5038345003"] == "t") return@jobLoop
                val title = job["title"]?.toString().orEmpty()
                val company = metadata["4169410003"]?.toString().orEmpty()
                val category = metadata["24623243003"]?.toString().orEmpty()
                if (!TossJobRule.accepts(category, title) || company.isBlank() || company == "기타") return@jobLoop
                val encodedCompany = URLEncoder.encode(company, StandardCharsets.UTF_8)
                emit(DiscoveredPosting("https://toss.im/career/job-detail?job_id=$id&company=$encodedCompany", company, title,
                    (job["location"] as? Map<*, *>)?.get("name")?.toString().orEmpty()))
            }
        }
    }

    override fun closureReason(browser: BrowserPage, posting: DiscoveredPosting): String? {
        if (!acceptsUrl(posting.url) || browser.currentUrl()?.let { URI(it).host } != "toss.im") return null
        val id = Regex("(?:^|&)(?:job_id|gh_jid)=(\\d+)(?:&|$)").find(URI(posting.url).rawQuery.orEmpty())?.groupValues?.get(1) ?: return null
        browser.waitFor("#__NEXT_DATA__")
        val unavailable = browser.evaluate("""id => {
            const node = document.querySelector('#__NEXT_DATA__');
            const page = node ? JSON.parse(node.textContent) : null;
            const query = page?.props?.pageProps?.prefetchResult?.dehydratedState?.queries?.find(q =>
                q.queryKey?.[1] === 'job-detail' && String(q.queryKey?.[2]) === id);
            if (!query || query.state?.status !== 'success') return false;
            const data = typeof query.state.data === 'string' ? JSON.parse(query.state.data) : query.state.data;
            return data?.job === null && data?.errorStatus === 404;
        }""", id) == true
        return if (unavailable) "토스 상세 SSR의 동일 공고 ID: job=null, errorStatus=404" else null
    }

    override fun extract(browser: BrowserPage, posting: DiscoveredPosting): ExtractedPosting {
        val expectedId = Regex("(?:^|&)(?:job_id|gh_jid)=(\\d+)(?:&|$)").find(URI(posting.url).rawQuery.orEmpty())?.groupValues?.get(1)
            ?: error("토스 상세 주소에 공고 ID가 없습니다.")
        val apiUrl = "$jobApi/$expectedId"
        val response = try {
            readJobDetails(browser, apiUrl)
        } catch (failure: BrowserHttpFailure) {
            if (isMissingOfficialJob(failure, apiUrl)) {
                throw PostingClosed("토스 공식 상세 API의 동일 공고 ID: HTTP 404, errorCode=not_found")
            }
            throw failure
        } as? Map<*, *>
            ?: error("토스 공식 상세 API 응답 형식 변경")
        check(response["resultType"] == "SUCCESS") { "토스 공식 상세 API 조회 실패: ${response["error"]}" }
        val job = response["success"] as? Map<*, *> ?: error("토스 공식 상세 API에 공고가 없습니다.")
        check((job["id"] as? Number)?.toLong()?.toString() == expectedId) { "토스 상세 공고 ID가 일치하지 않습니다." }
        val title = job["title"]?.toString().orEmpty()
        val metadata = (job["metadata"] as? List<*>)?.mapNotNull { value ->
            (value as? Map<*, *>)?.let { (it["id"] as? Number)?.toLong()?.toString().orEmpty() to it["value"] }
        }?.toMap().orEmpty()
        val category = metadata["24623243003"]?.toString().orEmpty()
        if (!TossJobRule.accepts(category, title) || job["internal_job_id"] == null) {
            throw PostingExcluded("토스 직무 규칙에서 제외: $category / $title")
        }
        val apiBody = browser.evaluate("""encodedHtml => {
            const decodedHtml = new DOMParser().parseFromString(encodedHtml, 'text/html').documentElement.textContent || '';
            const parsed = new DOMParser().parseFromString(decodedHtml, 'text/html');
            parsed.querySelectorAll('script,style').forEach(e => e.remove());
            parsed.querySelectorAll('p,div,li,h1,h2,h3,h4,br').forEach(e => e.append(document.createTextNode('\n')));
            return parsed.body.textContent.trim();
        }""", job["content"]?.toString().orEmpty())?.toString().orEmpty()
        val metadataBody = metadata[JOB_DESCRIPTION_METADATA_ID]?.toString()?.trim().orEmpty()
        val body = when {
            apiBody.length >= MIN_BODY_LENGTH -> apiBody
            metadataBody.length >= MIN_BODY_LENGTH -> metadataBody
            else -> extractRenderedBody(browser, posting, expectedId, title)
        }
        val deadline = job["application_deadline"]?.toString()?.takeIf { it.isNotBlank() }
        val expiryTime = job["expiryTime"]?.toString()?.let { Regex("\\d{1,2}:\\d{2}").find(it)?.value }
            ?.let { runCatching { LocalTime.parse(it) }.getOrNull() } ?: LocalTime.MAX
        val deadlineInstant = deadline?.let { value ->
            runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
                ?: runCatching { Instant.parse(value) }.getOrNull()
                ?: runCatching {
                    ZonedDateTime.of(LocalDate.parse(value.take(10)), expiryTime, ZoneId.of("Asia/Seoul")).toInstant()
                }.getOrNull()
        }
        val closed = deadlineInstant?.isBefore(Instant.now()) ?: job["expiryDate"]?.toString()?.takeIf { it.isNotBlank() }?.let { value ->
            runCatching {
                val localDate = LocalDate.parse(value.take(10))
                ZonedDateTime.of(localDate, expiryTime, ZoneId.of("Asia/Seoul")).toInstant().isBefore(Instant.now())
            }.getOrDefault(false)
        } ?: false
        val company = metadata["4169410003"]?.toString().orEmpty().ifBlank { posting.company }
        val location = (job["location"] as? Map<*, *>)?.get("name")?.toString().orEmpty().ifBlank { posting.location }
        return ExtractedPosting(title, company, location, body, closed)
    }

    /** The official detail API occasionally stalls for a single request; retry only that transient timeout once. */
    private fun readJobDetails(browser: BrowserPage, apiUrl: String): Any? {
        return try {
            browser.readJson(apiUrl)
        } catch (timeout: TimeoutError) {
            Thread.sleep(500)
            browser.readJson(apiUrl)
        }
    }

    private fun isMissingOfficialJob(failure: BrowserHttpFailure, expectedUrl: String): Boolean {
        if (failure.status != 404 || failure.url != expectedUrl) return false
        val response = runCatching {
            tools.jackson.databind.json.JsonMapper().readTree(failure.responseBody)
        }.getOrNull() ?: return false
        return response["resultType"]?.asString() == "FAIL" &&
            response["error"]?.get("errorCode")?.asString() == "not_found" &&
            response["error"]?.get("reason")?.asString() == "Job 정보를 찾을 수 없습니다."
    }

    /** API 목록에는 남아 있지만 상세 본문 필드가 짧은 경우, 동일 ID의 공개 상세 본문을 확인한다. */
    private fun extractRenderedBody(browser: BrowserPage, posting: DiscoveredPosting, expectedId: String, title: String): String {
        try {
            browser.navigatePosting(posting.url)
        } catch (failure: BrowserHttpFailure) {
            if (failure.status == 403) closureReason(browser, posting)?.let { throw PostingClosed(it) }
            throw failure
        }
        closureReason(browser, posting)?.let { throw PostingClosed(it) }
        val status = browser.responseStatus()
        if (status != null && status !in 200..399) throw BrowserHttpFailure(status, posting.url)
        val current = runCatching { URI(browser.currentUrl()) }.getOrNull()
        val currentId = current?.rawQuery.orEmpty().let { query ->
            Regex("(?:^|&)(?:job_id|gh_jid)=(\\d+)(?:&|$)").find(query)?.groupValues?.get(1)
        }
        check(current?.scheme == "https" && current.host == "toss.im" && current.path == "/career/job-detail" && currentId == expectedId) {
            "토스 상세 API 본문이 짧고 원문 페이지에서 같은 공고 ID를 확인하지 못했습니다: $expectedId"
        }
        browser.waitFor("[data-posting-prose='true']")
        val renderedTitle = browser.text("h1").orEmpty().replace(Regex("\\s+"), " ").trim()
        val expectedTitle = title.replace(Regex("\\s+"), " ").trim()
        check(renderedTitle == expectedTitle) { "토스 상세 API 본문이 짧고 원문 페이지 제목이 일치하지 않습니다: $expectedId" }
        return browser.text("[data-posting-prose='true']").orEmpty().trim().also {
            check(it.length >= MIN_BODY_LENGTH) { "토스 API·원문 페이지에서 충분한 공고 본문을 확인하지 못했습니다: $expectedId" }
        }
    }

    override fun prepareCapture(browser: BrowserPage, posting: DiscoveredPosting, expectedBodyText: String?) {
        val expectedTitle = posting.title.replace(Regex("\\s+"), " ").trim()
        val expectedBody = expectedBodyText.orEmpty()
        check(expectedTitle.isNotEmpty() && expectedBody.length >= MIN_BODY_LENGTH) { "토스 캡처에 제목 또는 공식 본문이 없습니다." }
        val rendered = browser.evaluate("""expected => {
            const normalize = text => (text || '').replace(/\s+/g, ' ').trim();
            const excerpt = normalize(expected.body).slice(0, 120);
            const actualTitle = normalize([...document.querySelectorAll('h1')].find(e => e.getClientRects().length)?.innerText);
            const container = document.querySelector('[data-posting-prose="true"]');
            const actualBody = normalize(container?.innerText);
            return actualTitle === normalize(expected.title) && excerpt.length >= 40 && actualBody.includes(excerpt);
        }""", mapOf("title" to expectedTitle, "body" to expectedBody)) as? Boolean
        if (rendered == true) return
        // API is the verified source of truth for this posting ID. If the live DOM uses a different
        // layout/body than that official response, preserve a clearly labelled API snapshot instead
        // of failing a valid posting or saving a misleading error/redirect page.
        browser.evaluate("""data => {
            const style = document.createElement('style');
            style.textContent = `*{box-sizing:border-box}html,body{margin:0;background:#f5f6f8;color:#191f28;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif}main{max-width:920px;margin:48px auto;padding:56px 64px;background:#fff;border:1px solid #e5e8eb;border-radius:18px}header{padding-bottom:24px;margin-bottom:36px;border-bottom:1px solid #e5e8eb;color:#6b7684;font-size:14px}h1{margin:0 0 32px;font-size:32px;line-height:1.35;letter-spacing:-.03em}.body{white-space:pre-wrap;overflow-wrap:anywhere;font-size:16px;line-height:1.8}@media(max-width:700px){main{margin:0;padding:32px 24px;border:0;border-radius:0}}`;
            const main = document.createElement('main');
            const header = document.createElement('header');
            header.textContent = '토스 채용 · 공식 상세 API 확인본';
            const heading = document.createElement('h1');
            heading.textContent = data.title;
            const body = document.createElement('div');
            body.className = 'body';
            body.textContent = data.body;
            main.append(header, heading, body);
            document.head.replaceChildren(style);
            document.body.replaceChildren(main);
            document.documentElement.lang = 'ko';
            document.title = data.title + ' · 토스 채용 공식 API';
        }""", mapOf("title" to expectedTitle, "body" to expectedBody))
    }

    companion object {
        private const val MIN_BODY_LENGTH = 120
        private const val JOB_DESCRIPTION_METADATA_ID = "4155730003"
    }

    override fun acceptsUrl(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "https" && uri.host == "toss.im" && uri.path == "/career/job-detail" &&
            Regex("(?:^|&)(?:job_id|gh_jid)=\\d+(?:&|$)").containsMatchIn(uri.rawQuery.orEmpty())
    }.getOrDefault(false)
}

/** 토스가 제공하는 Job Category를 우선하고 모호한 직무는 제외한다. */
private object TossJobRule {
    private val developmentCategories = setOf("Backend", "Frontend", "App", "Data Engineering", "ML", "Infra", "Device", "병역특례")
    private val excludedTitle = Regex("(?<![A-Za-z])QA(?![A-Za-z])|quality|test engineer|scientist|analyst|분석가|인재\\s*(?:풀|pool)|talent\\s*pool|게임|game (?:server|client)|기획|디자인|디자이너|어시스턴트|assistant|IT 운영|IT 담당|IDC|network|security|보안|Technical Writer|제품 관리자", RegexOption.IGNORE_CASE)
    private val softwareTitle = Regex("개발|엔지니어|engineer|developer|DevOps|SRE", RegexOption.IGNORE_CASE)
    private val businessExcluded = Regex("인재\\s*(?:풀|pool)|talent\\s*pool|researcher|리서처|analyst|분석가|sales\\s*(?:operations|support|enablement)|세일즈\\s*(?:운영|지원|교육)|영업\\s*(?:운영|지원)", RegexOption.IGNORE_CASE)
    private val businessTitles = mapOf(
        "Product Ownership" to Regex("product\\s*(?:owner|manager)|프로덕트\\s*(?:오너|매니저)|\\b(?:PM|PO)\\b", RegexOption.IGNORE_CASE),
        "Product Operations" to Regex("product\\s*manager|프로덕트\\s*매니저", RegexOption.IGNORE_CASE),
        "Product Design" to Regex("designer|디자이너|디자인", RegexOption.IGNORE_CASE),
        "Platform Design" to Regex("designer|디자이너|디자인", RegexOption.IGNORE_CASE),
        "Brand Design" to Regex("designer|디자이너|디자인", RegexOption.IGNORE_CASE),
        "Marketing" to Regex("marketing|마케팅|마케터|brand\\s*manager|브랜드\\s*매니저", RegexOption.IGNORE_CASE),
        "Sales" to Regex("sales|세일즈|영업|business\\s*development|account\\s*manager", RegexOption.IGNORE_CASE),
        "Strategy" to Regex("기획|전략\\s*매니저|planning|planner|strategy\\s*manager|marketing\\s*manager|마케팅\\s*매니저", RegexOption.IGNORE_CASE),
        "Bank" to Regex("(?:수신상품|여신상품|여신제도|기업여신)\\s*(?:심사)?기획", RegexOption.IGNORE_CASE),
        "IT Planning" to Regex("IT\\s*(?:기획|전략)|IT\\s*(?:planning|strategy)", RegexOption.IGNORE_CASE),
    )
    fun accepts(category: String, title: String): Boolean =
        (category in developmentCategories && !excludedTitle.containsMatchIn(title) && softwareTitle.containsMatchIn(title)) ||
            (!businessExcluded.containsMatchIn(title) && businessTitles[category]?.containsMatchIn(title) == true)
}
