# Dilar native rewrite — design

- **Date:** 2026-12-04
- **Status:** Approved 2026-12-04
- **Target release:** Dilar 1.7.0 (`versionCode` 3)
- **Source:** `extensions/dilar`

## Intent

Replace the WebView-based Dilar source with a fully native Mihon `HttpSource`.
The current implementation renders the site in an offscreen WebView to obtain
the API responses and the reader page list. That is slow, fragile, and makes
downloads and background refresh unreliable. The site's API and its encryption
have now been reverse-engineered and validated end-to-end, so the source can
behave like a normal native extension.

The user wants the Dilar source to work reliably in Mihon, including chapter
reading and downloads, without the WebView workarounds.

## Current state

- `Dilar.kt` is an `HttpSource`, but every network call goes through
  `ApiWebView` (an offscreen WebView) and every page list goes through
  `ReaderWebView` (which scrapes React fiber props from the rendered reader).
- `ApiWebView.kt` claims Dilar rejects OkHttp's TLS fingerprint with a 403.
  That is not true for `/api/*`: plain HTTP/2 clients receive 200.
- `ReaderWebView.kt` polls the rendered reader for up to three stable passes,
  then returns image URLs. It also reads a cookie that is not needed.
- The working tree contains uncommitted 1.6.2 WebView improvements. They are
  superseded by this rewrite.
- The site's API, crypto, and image gate have been verified with a Python
  reference implementation and a real OkHttp 4.12 client.

## Goals

- Native listing: popular, latest, search, details, chapter list.
- Native chapter reading: resolve the release, unlock the free pass, decrypt
  the chapter payload, and produce the page list.
- Native image loading and downloads through Mihon's normal `imageRequest`.
- Automatic refresh of short-lived media tokens and 30-minute pass tokens.
- Preserve the existing Arabic source name, language, filters, and library
  URL format.
- Remove `ApiWebView.kt` and `ReaderWebView.kt`; no WebView remains.
- Keep the APK small: no new runtime dependency for crypto.

## Non-goals

- Login, account sync, comments, ratings, or paid chapter purchases.
- Bypassing app-only or mobile-exclusive chapters.
- `s2` page descrambling or non-default page directories.
- Reading novels (`seriesType.title == "رواية"`).
- Reworking the filter taxonomy beyond fixing any stale category IDs.
- iOS or non-Mihon clients.

## Anti-goals

- Silently displaying scrambled or corrupted pages.
- Keeping a WebView fallback "just in case" in the main path.
- Leaking cookies, tokens, or the ECDH private key.
- Bypassing the site's access controls (free pass is used as the site intends).
- Breaking existing library entries or chapter URLs.

## Constraints

- Android `minSdk 23`, `compileSdk 35`, Kotlin 2.4.10, AGP 8.7.3.
- `compileOnly` dependencies: `extensions-lib`, OkHttp 5.4.0, jsoup, jspecify.
  Do not add a runtime crypto library.
- The `/uploads/*` image gate requires HTTP/2 and a consistent Chrome header
  set. OkHttp uses HTTP/2 by default; do not force HTTP/1.1.
- Media tokens are short-lived (observed 50 s to ~1 h). Pass tokens are
  30 minutes. The source must refresh them.
- The site can change its scheme or headers. Fail with a clear message rather
  than showing wrong pages.

## Approaches considered

1. **Native rewrite (chosen).** Replace both WebViews with OkHttp and a small
   Kotlin crypto layer. Fast, reliable, supports downloads and background
   refresh. Cost: port XSalsa20-Poly1305 and test it.
2. **Keep the WebViews, fix images only.** Keep 1.6.2's API/reader WebViews and
   change image requests to the proven headers. Smallest diff, but page
   discovery stays slow and fragile, and downloads/background refresh remain
   unreliable.
3. **Hybrid.** Native API/crypto plus a WebView fallback for app-only or future
   breakage. Best coverage, but the most code and two maintenance paths.

The user picked option 1. The rest of this document describes it.

## Verified protocol facts

### Plain JSON endpoints

All of these return normal JSON over HTTP/2 with no browser fingerprint:

- `GET /api/rankings`
- `GET /api/series?page={page}`
- `GET /api/series/{seriesId}`
- `GET /api/series/{seriesId}/chapters`
- `POST /api/search/filter` (body `{query, page, ...filters}`)
- `GET /api/categories`
- `GET /api/settings/public`

The chapter endpoint also works without the `series` query:

```text
GET /api/chapters/{releaseId}
```

It returns `series_id`, a nested `series` object, the `chapter` object, and
`storage_key`. This makes a cold refetch possible from a release id alone.

### Image gate verified on OkHttp 5.4.0

The extension compiles against OkHttp 5.4.0 and Mihon supplies the runtime
client. The `/uploads` gate was tested with both OkHttp 4.12.0 and 5.4.0:

| Client | Protocol | Headers | Result |
| --- | --- | --- | --- |
| OkHttp 4.12.0 | h2 | full Chrome set | 200 WebP |
| OkHttp 4.12.0 | h2 | no `Accept` | 403 |
| OkHttp 4.12.0 | http/1.1 | full Chrome set | 403 |
| OkHttp 5.4.0 | h2 | full Chrome set | 200 WebP |
| OkHttp 5.4.0 | h2 | no `Accept` | 403 |
| OkHttp 5.4.0 | http/1.1 | full Chrome set | 403 |

The gate is therefore about HTTP/2 plus the header set, not the OkHttp major
version. Android's platform TLS is a further difference, but the gate is not
TLS-fingerprint based: a plain Python HTTP/2 client also passes.

### Encrypted chapter responses

`GET /api/chapters/{releaseId}?series={seriesId}` is encrypted when the request
carries `X-DH-Pub`. Without it the server returns `426` with
`{"code":"CRYPTO_REQUIRED"}`. The server always answers with envelope `v=17`
even when the client advertises only scheme 1, so scheme 17 must be implemented.

Envelope shape:

```json
{"v":17,"e":1,"epk":"<base64url>","iv":"<base64url>","ct":"<base64url>","tag":"<base64url>"}
```

`epk` is the server's ephemeral P-256 public key as a 65-byte uncompressed
point (`0x04 || X || Y`). `ct` and `tag` are separate base64url fields.

### Chapter flow

1. `GET /api/chapters/{releaseId}?series={seriesId}` (locked).
2. If `free_pass_required` is true:
   `POST /api/chapters/{releaseId}/unlock/free` with body `{}`.
   Response: `{"token":"...","ttl_seconds":1800}`.
3. `GET /api/chapters/{releaseId}?series={seriesId}` with
   `X-Unlock-Free-Chapter: {token}`.
4. The unlocked response contains `media_token`,
   `media_token_expires_in`, and `assets_enc`.
5. Decrypt `assets_enc` with the pass token and media token. The result:
   `{pages:[{url,order,width,height}], webp_pages:[], storage_key:"233/..."}`.
6. Build image URLs and, optionally,
   `POST /api/chapters/{releaseId}/view` with body `{}` (fire-and-forget).

If `free_pass_required` is false, the locked response may already contain
top-level `pages`; use them directly. If it still contains `assets_enc`, attempt
`unlock/free` once to obtain a pass token, then try an empty pass token if
unlock is refused. `openAssets` takes a non-null pass token and receives `""`
in that fallback. Every manga chapter sampled across five series required a
free pass, so this is a defensive branch rather than the normal path.

The `assets_enc` shape is
`{"v":1,"k":...,"e":...,"s":"<base64url>","iv":"...","ct":"...","tag":"..."}`.

### Crypto formulas

All base64 is URL-safe, no padding. `u16(n)` is a big-endian 16-bit length.

**Scheme 17 (server default):**

```text
serverRaw = b64url(epk)                 // 65 bytes
iv        = b64url(iv)
flag      = e                           // JSON number in practice
shared    = ECDH(clientPrivate, serverPublic)

salt = HMAC-SHA256(
    key  = serverRaw || clientPublicRaw,
    data = u16(iv.size) || iv,
)

label  = "dilar.response.ecies.v17"
digest = SHA-256(
    u16(label.size) || label ||
    u16(2) || "17" ||
    u16(1) || flag.toString() ||
    u16(serverRaw.size) || serverRaw ||
    u16(iv.size) || iv
)
info = "dilar.response.ecies.v17|" + flag + "|" + b64url(digest)

okm   = HKDF-SHA256(ikm=shared, salt=salt, info=info, length=56)
plain = XSalsa20Poly1305.open(
    ciphertext = tag || ct,
    nonce      = okm[32..56],
    key        = okm[0..32],
)
```

**Scheme 1 (fallback, implement for robustness):**

```text
key   = HKDF-SHA256(
    ikm  = shared,
    salt = clientPublicRaw || serverRaw,
    info = "dilar.response.ecies.v1|" + flag,
    length = 32,
)
plain = AES-256-GCM(key, iv, ct || tag)
```

**Inner page payload (`assets_enc`):**

```text
key = HKDF-SHA256(
    ikm  = passToken + "|" + mediaToken,
    salt = b64url(assets_enc.s),
    info = "dilar.media.payload.v1|" + assets_enc.e,
    length = 32,
)
plain = AES-256-GCM(key, b64url(iv), b64url(ct) || b64url(tag))
```

### XSalsa20-Poly1305

NaCl secretbox layout: `tag(16) || ciphertext`.

- XSalsa20 = HSalsa20(key, nonce[0..16]) → subkey, then
  Salsa20/20(subkey, nonce[16..24]).
- The first 32 bytes of the keystream are the Poly1305 key.
- Ciphertext starts at keystream offset 32 and is XORed with the plaintext.
- Poly1305 is computed over the ciphertext (with the standard 16-byte block
  padding and the 1-bit final block), then compared in constant time.
- Verify the tag before decrypting; throw on mismatch.

Port a small, well-reviewed implementation (Tink's Apache-2.0
`XSalsa20Poly1305`/`Salsa20`/`Poly1305` is a suitable reference) and test it
against PyNaCl vectors. Do not add a runtime dependency.

## Design

### File layout

```text
extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/
  Dilar.kt          # HttpSource overrides, listing/search/details/chapters,
                    # page list, imageRequest
  DilarClient.kt    # DilarApi, OkHttp transport, headers, chapter flow,
                    # token/cache refresh, image URLs, error mapping
  DilarCrypto.kt    # ECDH, HKDF, AES-GCM, XSalsa20-Poly1305, base64url
  DilarParser.kt    # pure JSON -> SManga/SChapter/PageAssets/pagination
  DilarUrls.kt      # pure manga/chapter URL builders and id extraction
  Filters.kt        # unchanged (tri-state filters, category IDs)
```

Delete `ApiWebView.kt` and `ReaderWebView.kt`.

### Request identity

Use one consistent desktop Chrome identity for API and image requests. This is
the combination proven to pass the image gate over HTTP/2.

```text
User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36
            (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36
```

API headers:

```text
Accept: application/json, text/plain, */*
Accept-Language: ar,en-US;q=0.9,en;q=0.8
Referer: https://dilar.tube/
X-Requested-With: XMLHttpRequest
X-Client-Form: desktop
X-Crypto-Caps: 1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17
X-DH-Pub: <base64url of the client's raw P-256 public key>
```

Image headers:

```text
Accept: image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8
Accept-Language: ar,en-US;q=0.9,en;q=0.8
Cache-Control: no-cache
Pragma: no-cache
Priority: u=1, i
Referer: <reader URL for this chapter>
Sec-Ch-Ua: "Chromium";v="158", "Not.A/Brand";v="24", "Brave";v="158"
Sec-Ch-Ua-Mobile: ?0
Sec-Ch-Ua-Platform: "Windows"
Sec-Fetch-Dest: empty
Sec-Fetch-Mode: cors
Sec-Fetch-Site: same-origin
```

Do not send `Accept: application/json` on image requests; a Chrome UA with a
non-image `Accept` is exactly what gets a 403. OkHttp may add
`Accept-Encoding: gzip`; that is fine. Do not force HTTP/1.1.

### DilarCrypto

Pure Kotlin/JVM, no Android APIs, so it can be unit-tested on the JVM.

- Generate one P-256 keypair per `Dilar` instance. Encode the public key as the
  65-byte uncompressed point.
- `openEnvelope(envelope: JSONObject, keyPair: KeyPair): JSONObject` handles
  scheme 17 and scheme 1.
- `openAssets(assetsEnc: JSONObject, passToken: String, mediaToken: String): JSONObject`.
- `b64UrlEncode/Decode`, `u16`, HKDF, AES-GCM, XSalsa20-Poly1305 helpers.
- Use `java.security` (`KeyPairGenerator`, `KeyFactory`, `KeyAgreement`),
  `javax.crypto` (`Mac`, `Cipher`), and `java.security.MessageDigest`.
- AES-GCM: `Cipher.getInstance("AES/GCM/NoPadding")` with a 12-byte IV and a
  128-bit tag; concatenate `ct || tag` before decrypting.
- HKDF: implement extract/expand with `Mac HmacSHA256`.
- Base64url: implement manually or use a small pure-Kotlin helper; avoid
  `android.util.Base64` so JVM tests work and minSdk 23 is safe.

### DilarClient

Holds the keypair, the API/image header builders, the JSON transport, and the
in-memory caches. Every client call is blocking and uses `execute()`; `Dilar`
wraps listing/search/page-list calls in `Dispatchers.IO`. The synchronous
`imageRequest` refresh calls the same chapter routine directly. One routine,
two callers, no `runBlocking`.

`DilarApi.get`/`post` return the raw response object. The client checks every
response for an envelope (`v`, `e`, `epk`, `iv`, `ct`, `tag` all present) and
decrypts it with its keypair before returning it; plain JSON passes through.
This is required because the chapter endpoint replies with a scheme-17 envelope
whenever `X-DH-Pub` is sent. An envelope decryption failure maps to the crypto
error message.

```kotlin
internal class DilarClient(
    private val api: DilarApi,
    private val baseUrl: String,
    private val now: () -> Long = System::currentTimeMillis,
    private val keyPair: KeyPair = DilarCrypto.generateKeyPair(),
)

internal interface DilarApi {
    fun get(path: String, headers: Headers): JSONObject
    fun post(path: String, body: JSONObject, headers: Headers): JSONObject
    fun postAsync(path: String, body: JSONObject, headers: Headers)
}
```

Public surface (names are illustrative; the builder may adjust):

- `fun apiHeaders(): Headers`
- `fun imageHeaders(referer: String): Headers`
- `fun getJson(path: String): JSONObject`
- `fun postJson(path: String, body: JSONObject, extraHeaders: Headers = Headers.headersOf()): JSONObject`
- `fun openChapter(releaseId: String, readerUrl: String): CachedChapter`
- `fun freshImageUrl(readerUrl: String, imagePath: String): String`
- `fun markViewed(releaseId: String)`

`openChapter` algorithm:

1. If a cached chapter for `releaseId` has pages and its media token is valid
   for more than the caller's threshold (30 s for `openChapter`, 60 s for
   `freshImageUrl`), return it. A cached token with 30–60 s left is returned by
   `openChapter` but refreshed by `freshImageUrl`.
2. Otherwise, lock on `releaseId`. The cache is keyed by release id and stores
   the reader URL for the image `Referer`. A cold call is allowed: the chapter
   endpoint works without the `series` query, so a page list restored after
   process death can still refetch.
3. Re-check the cache inside the lock.
4. Fetch the chapter JSON, sending a valid cached pass token as
   `X-Unlock-Free-Chapter` on this first fetch.
5. If `free_pass_required` and the cached pass token is missing/expired,
   call `unlock/free`; store the token and its expiry. If `free_pass_required`
   is false, skip unlock unless `assets_enc` is present and no valid pass token
   exists; then attempt unlock once. If that unlock is refused with 403 /
   `GRANT_DISABLED`, decrypt the current response's `assets_enc` with an empty
   pass token instead of re-fetching. Other unlock errors are mapped.
6. Re-fetch the chapter with `X-Unlock-Free-Chapter` when the first response
   was locked and a pass token now exists. If step 5 already has a usable
   unlocked response or the empty-token fallback, use it.
7. Decrypt `assets_enc` when present; otherwise use top-level `pages` if
   non-empty; otherwise throw "not a manga chapter".
8. Prefer `webp_pages` only when it is non-empty and the same length as
   `pages`; otherwise use `pages`. Sort by `order`.
9. Reject unsupported page formats: `s2 != null`, `fw != null`, or a `dir`
   other than `hq`. Throw a clear "unsupported page format" error rather than
   returning scrambled images.
10. Build and store `CachedChapter` with:
    - `seriesId` (from `series_id`), `releaseId`, `readerUrl`
    - `storageKey`, `pages` — both come from the decrypted assets payload;
      the chapter response's own `storage_key` is null after unlock
    - `mediaToken`, `mediaTokenExpiresAt`
    - `passToken`, `passExpiresAt`
11. Evict old entries (older than 30 min, or more than 8 chapters).
12. Return the cached chapter.

`freshImageUrl`:

- Parse `releaseId` from the reader URL's `release` query parameter. The
  chapter endpoint does not need `series`, so no other key is required.
- Look up the chapter by `releaseId`. If missing (process death, eviction, or a
  page list cached by 1.6.2), call the shared load routine to refetch and
  decrypt it. This is why `Page.url` carries the full reader URL.
- If `mediaTokenExpiresAt - now > 60_000`, build the URL immediately.
- Otherwise lock and refresh: re-fetch the chapter (and unlock if the pass token
  expired), re-decrypt `assets_enc`, update the cache, then build the URL.
- The `imagePath` may be a raw asset path (`1.webp`) or a full `/uploads/...`
  URL from a 1.6.2 page cache; for a full URL use its last path segment.
- Build with `HttpUrl.Builder`:
  `/uploads/releases/{storageKey}/{dir}/{page.url}?t={mediaToken}`.
  `storageKey` contains a slash (`233/168-...`); use `addPathSegments` so each
  segment is encoded.
- `Page.imageUrl` holds the page asset path from the payload (`1.webp`).
  `freshImageUrl` also accepts a full `/uploads/...` URL from a 1.6.2 page
  cache and uses its last path segment, so both page-list formats load.

`markViewed`: `POST /api/chapters/{releaseId}/view` with `{}` and API headers,
using `enqueue`; ignore failures.

### Token expiry

- Pass token: use `expires_at` (epoch milliseconds) from `unlock/free`. If
  absent, use `ttl_seconds`; if both are absent, default to 1800 s. Refresh
  60 s early. The token is base64url JSON, not a JWT; do not split on dots.
- Media token: use `media_token_expires_in` seconds (default 300 if absent).
  Refresh 60 s early. If it is 0 or negative, refresh immediately.
- The site also accepts a cached media token for a grace period after its
  advertised TTL. The refresh path is still required for long reads/downloads.
- On a 401/403 during refresh, clear the pass token and unlock once. If it
  still fails, surface the mapped error.

### DilarParser

Move the pure parsing out of `Dilar.kt` so it can be tested without Android.
`SManga.create()` and `SChapter.create()` are stubs in the compileOnly jar and
throw in JVM tests, so the parser takes factories:

```kotlin
internal class DilarParser(
    private val mangaFactory: () -> SManga = { SManga.create() },
    private val chapterFactory: () -> SChapter = { SChapter.create() },
) {
    fun toSManga(item: JSONObject, baseUrl: String): SManga
    fun parseRankings(root: JSONObject, baseUrl: String): MangasPage
    fun parseSeriesPage(root: JSONObject, page: Int, baseUrl: String): MangasPage
    fun parseSearch(root: JSONObject, page: Int, baseUrl: String): MangasPage
    fun parseChapters(root: JSONObject, mangaUrl: String, now: Long): List<SChapter>
    fun parsePages(root: JSONObject): PageAssets
    fun parseDate(value: String): Long
    fun isNovel(item: JSONObject): Boolean
    fun coverUrl(baseUrl: String, seriesId: String, cover: String): String?
}
```

`parseChapters` rules:

- Skip a chapterization when its own `app_only == true` and its
  `app_only_until` is null or in the future. A missing value, JSON `null`, the
  string `"null"`, or a blank value counts as no date. Include it once the date
  has passed. The chapterization and each release both carry these fields.
- Skip a release when `app_only == true` and `app_only_until` is null or in the
  future. Include it once the date has passed.
- Skip releases with `has_rev_link == true` (external-link chapters) to avoid
  broken entries.
- Use `release.id` as the release id.
- Strip a trailing `.00` from `chapter` before building the URL and name,
  matching 1.6.2's library URLs. `name` is `number` plus ` - title` when the
  title is non-blank. Treat the JSON string `"null"` as blank in `title`,
  `summary`, and `cover`.
- `SChapter.url = "$mangaUrl/$number#$releaseId"`, preserving the existing
  library URL format.
- `chapter_number = number.toFloatOrNull() ?: -1f`.
- `date_upload` from `created_at`.
- Sort by chapter number descending.

`parsePages` reads `{pages, webp_pages, storage_key}` from the decrypted
payload. It chooses `webp_pages` only when non-empty and the same length as
`pages`; sorts by `order` (falling back to array index); and throws the
unsupported-format error when any page has a non-null `s2` or `fw`, or a `dir`
other than `hq`/absent. `storage_key` must be non-blank.

### Dilar (HttpSource)

- `name = "Dilar"`, `lang = "ar"`, `baseUrl = "https://dilar.tube"`,
  `supportsLatest = true`, `versionId = 2` (must not change).
- `headersBuilder()` returns the API headers, including `X-DH-Pub`.
  Initialize the keypair/client before this is called (property initializer or
  `by lazy` with a stable keypair).
- All network overrides wrap the client call in `withContext(Dispatchers.IO)`.
- `getPopularManga`: `GET /api/rankings`, parse `topSeries`, skip novels,
  `MangasPage(mangas, false)`.
- `getLatestUpdates`: `GET /api/series?page=$page`, parse `series`,
  `currentPage`/`totalPages`.
- `getSearchManga`: `POST /api/search/filter` with the existing body:
  `query`, `page`, `seriesType` include/exclude (exclude `99`),
  `categories` include/exclude, `oneshot`, `storyStatus`, `translationStatus`,
  `over17`. Parse `rows`, `total`, `page`, `perPage`, `totalPages`.
- `getMangaUpdate`: `GET /api/series/{id}` and
  `GET /api/series/{id}/chapters`; parse details and chapters. Derive the id
  with `manga.url.substringBefore("/")`, not `substringBeforeLast`, so a title
  containing a slash cannot corrupt the id.
- `getPageList`:
  - `releaseId = chapter.url.substringAfterLast("#")`
  - `readerUrl = getChapterUrl(chapter)`
  - `val cached = withContext(Dispatchers.IO) { api.openChapter(releaseId, readerUrl) }`
  - `api.markViewed(releaseId)`
  - Return `cached.pages.mapIndexed { index, page ->
    Page(index, url = cached.readerUrl, imageUrl = page.url) }`.
  - `Page.url` is deliberately the full reader URL, matching the page lists
    cached by 1.6.2. This makes cold recovery and old caches work.
  - `Page.imageUrl` is the raw page asset path (`1.webp`); `freshImageUrl`
    rebuilds the full URL with the current storage key and media token.
- `imageRequest`:
  - `readerUrl = page.url`
  - `imagePath = page.imageUrl`
  - `url = api.freshImageUrl(readerUrl, imagePath)`
  - `GET(url, api.imageHeaders(readerUrl))`
- `getMangaUrl` / `getChapterUrl`: keep the current browser URLs.
- `getFilterList`: keep the existing filters.

### Reader URL

Build the same reader URL the site uses:

```text
https://dilar.tube/reader/{seriesId}/{title}/{number}?release={releaseId}
```

The title path segment may contain spaces and Arabic text; use
`HttpUrl.Builder.addPathSegment`. Store it in `CachedChapter.readerUrl` for the
image `Referer`.

### Errors

Map API errors to Arabic messages:

| Condition | Message |
| --- | --- |
| `UNLOCK_REQUIRED` / `FREE_PASS_REQUIRED` | `هذا الفصل يتطلب فتحًا مجانيًا. أعد المحاولة.` |
| `RATE_LIMITED` / HTTP 429 | `تم تجاوز الحد. انتظر قليلًا ثم أعد المحاولة.` |
| `NOT_FOUND` / HTTP 404 | `الفصل غير متوفر.` |
| `GRANT_DISABLED` | `هذا الفصل غير متاح للقراءة.` |
| `SCHEME_UNSUPPORTED` | `صيغة التشفير غير مدعومة. حدّث الإضافة.` |
| Crypto/tag failure | `تعذر فك تشفير صفحات الفصل. حدّث الإضافة.` |
| `app_exclusive` / mobile-exclusive | `هذا الفصل متاح في تطبيق Dilar فقط.` |
| Network/HTML block page | `تعذر الاتصال بالموقع. أعد المحاولة.` |
| `s2`/unsupported page format | `صيغة صفحات هذا الفصل غير مدعومة.` |

Do not retry a Cloudflare block in a loop. A single refresh attempt is enough.

### Versioning and docs

- `build.gradle.kts`: `versionCode = 3`, `versionName = "1.7.0"`.
- `README.md`: replace the WebView note with a native note; add a 1.7.0
  changelog entry covering native API/crypto, native images/downloads, token
  refresh, and removal of the WebViews.
- `scripts/package_repo.py`: update the Dilar version to 1.7.0.
- Delete `ApiWebView.kt` and `ReaderWebView.kt`.
- Commit the design doc under `docs/superpowers/specs/` as the skill requires.

## Testing and verification

### Unit tests (JVM)

Add a test source set to the module:

```kotlin
sourceSets {
    getByName("test").java.srcDirs("test")
}
dependencies {
    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.github.keiyoushi:extensions-lib:42255ee5fa")
    testImplementation("com.squareup.okhttp3:okhttp:5.4.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
}
```

`compileOnly` dependencies are not on the test classpath, so the test source
set repeats `extensions-lib` (for `SManga`/`SChapter`/`Page`), OkHttp (for the
client tests), and kotlinx-serialization-json (for `SManga.memo`).

Tests:

- **XSalsa20-Poly1305 known-answer test.** Generate a vector with PyNaCl
  (`SecretBox`), hardcode key/nonce/plaintext/ciphertext, assert `open`.
- **Scheme 17 envelope vector.** Generate with a fixed client keypair and fixed
  server keypair using Python; hardcode the envelope JSON and expected
  plaintext; assert `openEnvelope`.
- **Scheme 1 envelope vector.** Same approach with AES-GCM.
- **`assets_enc` vector.** Fixed pass token, media token, salt, IV, plaintext.
- **Base64url/HKDF edge cases.** Empty salt, non-block-aligned lengths.
- **Parser tests.** Small JSON fixtures for a series, chapter list, search
  response, and page payload; assert titles, cover URLs, dates, chapter
  numbers, app-only skipping, page ordering, and image paths.
- **Token cache tests.** A fake clock verifies refresh at the 60 s threshold
  and pass-token expiry. Abstract `now` so this is deterministic.

Generate the crypto vectors with the existing Python environment
(`cryptography`, `pynacl`) and commit them as JSON constants in the test file.
Do not depend on the live site in unit tests.

### Build and integration

- Gradle 8.14.3 is already installed at
  `D:\android-build\gradle\gradle-8.14.3`. The machine's `JAVA_HOME` points to a
  missing directory, so set it explicitly:
  `C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot`.
  Set `GRADLE_USER_HOME=D:\Temp\opencode\gradle-home` (the default user home
  fails to initialize Gradle's native services).
- `gradle.bat :extensions:dilar:assembleDebug`
- `gradle.bat :extensions:dilar:testDebugUnitTest`
- If the image headers change, re-run the OkHttp 5.4.0 gate probe in
  `D:\Temp\opencode\dilar\probe_okhttp5.py`. It uses the jars in
  `D:\Temp\opencode\dilar\okhttp5` and must return `200 WebP` over h2.
- Live verification: the existing Python reference
  (`D:\Temp\opencode\dilar\probe.py`) already proves resolve → unlock →
  decrypt → pages. Run it once more before the Kotlin smoke test.
- Manual Mihon smoke test:
  1. Install the debug APK.
  2. Browse popular, latest, and search.
  3. Open The Villainess Reverses the Hourglass chapter 63; verify 10 pages.
  4. Open a second chapter and a chapter from another series.
  5. Download a chapter and verify the CBZ contains the images.
  6. Leave a chapter open past the media-token TTL and verify the next page
     refresh still loads.
  7. Confirm app-only chapters are absent.

## Risks and mitigations

| Risk | Mitigation |
| --- | --- |
| Cloudflare tightens the `/uploads` gate | Centralize the exact header set; fail with a clear error; the header set is verified with OkHttp 4.12 and 5.4.0. |
| Site changes the crypto scheme | Implement schemes 1 and 17; map `SCHEME_UNSUPPORTED`; keep the formulas in `DilarCrypto` isolated for a small future patch. |
| XSalsa20-Poly1305 port bug | Known-answer tests, PyNaCl cross-check, constant-time tag verification, reject on mismatch. |
| Media token expires mid-read/download | Refresh-on-demand in `freshImageUrl`; cache pass tokens; re-decrypt on refresh. |
| Free unlock rate limit | Cache pass tokens; one retry; clear rate-limit message. |
| App-only/mobile-exclusive chapters | Hide app-only releases; clear error for app-exclusive responses. |
| `s2`/non-default page formats | Detect and throw; do not render scrambled pages. |
| API field changes | Defensive parsing; parser tests; skip malformed rows. |
| Build environment lacks Gradle | Gradle 8.14.3 is installed at `D:\android-build\gradle`; set the Adoptium JDK and a local `GRADLE_USER_HOME`. |

## What is left to the builder

- Exact class/method names and visibility, within the layout above.
- Whether to keep `getMangaUpdate` as the entry point or split into the standard
  `HttpSource` request/parse methods. Keeping the current override is fine.
- Exact test fixture format and whether to test the client cache with a fake
  `DilarApi` or a fake clock around `DilarClient`.
- Error message wording beyond the table above.
- The precise Gradle invocation and whether to build debug or release first.
- Whether to add a small `DilarCrypto` self-test entry point for manual device
  verification (optional; unit tests are the primary check).

## Approval

This design is ready for review. Once approved, the next step is the
implementation plan, then the code and tests.
