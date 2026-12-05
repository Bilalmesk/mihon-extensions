# Dilar Native Rewrite Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace Dilar's offscreen WebViews with a native Mihon `HttpSource` that talks to the site's JSON API, decrypts chapter payloads in Kotlin, and loads/downloads images through normal Mihon requests.

**Architecture:** `Dilar` keeps the `HttpSource` surface but delegates JSON to a blocking `DilarClient` (OkHttp + `DilarApi`), parsing to `DilarParser`, URL building to `DilarUrls`, and crypto to `DilarCrypto`. The client caches per-release media/pass tokens and refreshes them on demand, so `imageRequest` can rebuild a fresh image URL even after process death. `ApiWebView.kt` and `ReaderWebView.kt` are deleted.

**Tech Stack:** Kotlin 2.4.10, Android Gradle Plugin 8.7.3, OkHttp 5.4.0 (`compileOnly`), `extensions-lib` `42255ee5fa`, `org.json`, JUnit 4 + `kotlin-test-junit`, `kotlinx-serialization-json` for test fakes.

**Spec:** `docs/superpowers/specs/2026-12-04-dilar-native-rewrite-design.md`

## Global Constraints

- Module: `extensions/dilar`; package `eu.kanade.tachiyomi.extension.ar.dilar`.
- `minSdk 23`, `compileSdk 35`, `targetSdk 35`, Java 17, Kotlin JVM target 17.
- `compileOnly` dependencies only: `com.github.keiyoushi:extensions-lib:42255ee5fa`, `com.squareup.okhttp3:okhttp:5.4.0`, `org.jsoup:jsoup:1.22.2`, `org.jspecify:jspecify:1.0.0`. No runtime crypto library.
- `name = "Dilar"`, `lang = "ar"`, `baseUrl = "https://dilar.tube"`, `supportsLatest = true`, `versionId = 2` (must not change).
- No WebView remains in the module. No `ApiWebView.kt`, no `ReaderWebView.kt`, no `android.webkit` imports.
- API identity: the spec's full desktop Chrome 158 header set — UA, `Accept: application/json, text/plain, */*`, `Accept-Language: ar,en-US;q=0.9,en;q=0.8`, `Referer: https://dilar.tube/`, `X-Requested-With: XMLHttpRequest`, `X-Client-Form: desktop`, `X-Crypto-Caps: 1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17`, and `X-DH-Pub` = base64url of the client's 65-byte uncompressed P-256 public key.
- Image identity: same UA, `Accept: image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8`, the exact `Sec-Ch-Ua` / `Sec-Fetch-*` / `Referer` set from the spec, over HTTP/2. Never send `Accept: application/json` on `/uploads/*`.
- Crypto formulas, page-payload formula, and scheme 17 details are in the spec's **Crypto formulas** and **XSalsa20-Poly1305** sections. The spec is authoritative.
- `Page.url` is the full reader URL (this preserves page lists cached by 1.6.2). `Page.imageUrl` is the page asset path (`1.webp`). `freshImageUrl` also accepts a full `/uploads/...` URL from a 1.6.2 page cache, so old and new page lists both work.
- Arabic error messages are exact; use the spec's table.
- Build commands (from the repository root):

  ```powershell
  $env:JAVA_HOME="C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot"
  $env:GRADLE_USER_HOME="D:\Temp\opencode\gradle-home"
  & "D:\android-build\gradle\gradle-8.14.3\bin\gradle.bat" :extensions:dilar:testDebugUnitTest
  & "D:\android-build\gradle\gradle-8.14.3\bin\gradle.bat" :extensions:dilar:assembleDebug
  ```

## Review Focus

- A manga title containing `/` must not corrupt the series id or the chapter URL. Owning tests: Task 3 (`parseSeriesPage`, `DilarUrls.seriesId`) and Task 3 (`DilarUrls.chapter`).
- A page list restored after process death or cache eviction must still load images. Owning test: Task 4 (`cold cache refetches chapter and builds image url`).
- A media token that expires mid-read must refresh and continue. Owning test: Task 4 (`refreshes media token within sixty seconds of expiry`).
- App-only releases and chapterizations must disappear while `app_only_until` is in the future, and appear once it has passed. Owning test: Task 3 (`parseChapters` test).
- Pages delivered out of order, or with a usable `webp_pages` list, must be ordered correctly. Owning test: Task 3 (`parsePages` tests).
- Existing library chapter URLs must not change format. 1.6.2 strips a trailing `.00`, so `.../63#20176` must stay `.../63#20176`, not become `.../63.00#20176`. Owning test: Task 3 (`keeps the 1_6_2 number format and chapter title`).
- A page list cached by 1.6.2 stores a full image URL without the media token. It must still load. Owning test: Task 4 (`accepts a full image url from an older page cache`).

---

## Pre-flight: checkpoint the uncommitted 1.6.2 work

The working tree contains the 1.6.2 WebView changes. Commit them as a checkpoint so the rewrite diffs are reviewable; 1.7.0 supersedes them and no 1.6.2 release is made. Do not add `opencode.json`.

- [ ] **Step 1: Verify the working tree**

  Run: `git status --short`
  Expected: `README.md`, `extensions/dilar/build.gradle.kts`, `extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/Dilar.kt`, `.../ReaderWebView.kt`, and `scripts/package_repo.py` are modified; `docs/` and `opencode.json` are untracked.

- [ ] **Step 2: Commit the checkpoint and design doc**

  ```powershell
  git add README.md extensions/dilar/build.gradle.kts extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/Dilar.kt extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/ReaderWebView.kt scripts/package_repo.py docs/superpowers/specs/2026-12-04-dilar-native-rewrite-design.md docs/superpowers/plans/2026-12-04-dilar-native-rewrite.md
  git commit -m "chore(dilar): checkpoint 1.6.2 work and design plan"
  ```

---

### Task 1: Crypto primitives

**Files:**
- Create: `extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/DilarCrypto.kt`
- Create: `extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarCryptoTest.kt`
- Modify: `extensions/dilar/build.gradle.kts`

**Interfaces:**
- Consumes: nothing.
- Produces (all in `DilarCrypto`):
  - `internal object DilarCrypto`
  - `fun b64UrlEncode(bytes: ByteArray): String`
  - `fun b64UrlDecode(text: String): ByteArray`
  - `fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray`
  - `fun openAesGcm(key: ByteArray, iv: ByteArray, sealed: ByteArray): ByteArray` (`sealed` is `ct || tag`)
  - `fun openSecretBox(sealed: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray` (`sealed` is `tag || ct`)
  - `internal class DilarCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)`

- [ ] **Step 1: Add the test source set and dependencies**

  In `extensions/dilar/build.gradle.kts`, inside the existing `android { sourceSets { ... } }` block, add:

  ```kotlin
  getByName("test").java.srcDirs("test")
  ```

  In `dependencies`, add:

  ```kotlin
  testImplementation(kotlin("test-junit"))
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.json:json:20240303")
  testImplementation("com.github.keiyoushi:extensions-lib:42255ee5fa")
  testImplementation("com.squareup.okhttp3:okhttp:5.4.0")
  testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
  ```

- [ ] **Step 2: Write the failing primitive tests**

  Create `extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarCryptoTest.kt`:

  ```kotlin
  package eu.kanade.tachiyomi.extension.ar.dilar

  import kotlin.test.Test
  import kotlin.test.assertContentEquals
  import kotlin.test.assertEquals
  import kotlin.test.assertFailsWith

  class DilarCryptoTest {
      @Test
      fun `base64url round trips without padding`() {
          val bytes = byteArrayOf(0xfb.toByte(), 0xff.toByte(), 0x00, 0x01)
          assertEquals("-_8AAQ", DilarCrypto.b64UrlEncode(bytes))
          assertContentEquals(bytes, DilarCrypto.b64UrlDecode("-_8AAQ"))
          assertContentEquals(ByteArray(0), DilarCrypto.b64UrlDecode(""))
      }

      @Test
      fun `hkdf matches RFC 5869 test case 1`() {
          val ikm = ByteArray(22) { 0x0b }
          val salt = hex("000102030405060708090a0b0c")
          val info = hex("f0f1f2f3f4f5f6f7f8f9")
          val okm = DilarCrypto.hkdfSha256(ikm, salt, info, 42)
          assertEquals(
              "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
              okm.toHex(),
          )
      }

      @Test
      fun `hkdf treats an empty salt as zeros`() {
          val okm = DilarCrypto.hkdfSha256(
              ByteArray(22) { 0x0b },
              ByteArray(0),
              ByteArray(0),
              42,
          )
          assertEquals(
              "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
              okm.toHex(),
          )
      }

      @Test
      fun `opens aes-gcm known answer`() {
          val key = ByteArray(32) { it.toByte() }
          val iv = ByteArray(12) { it.toByte() }
          val sealed = DilarCrypto.b64UrlDecode("I2u6erfFo37-bPDo3MkTA-yh6RSRFSwLXRUIU6hxjEkI1qbdi5FCu3hY")
          assertEquals("dilar aes-gcm known answer", DilarCrypto.openAesGcm(key, iv, sealed).decodeToString())
      }

      @Test
      fun `opens secretbox known answer`() {
          val key = DilarCrypto.b64UrlDecode("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
          val nonce = DilarCrypto.b64UrlDecode("ZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXp7")
          val sealed = DilarCrypto.b64UrlDecode("Ks_6td4LparSCgbzEj8fX2bQ9ahIlr2M049G4FXr2zhVxFfQioYqddV7J-Y")
          assertEquals("dilar secretbox known answer", DilarCrypto.openSecretBox(sealed, nonce, key).decodeToString())
      }

      @Test
      fun `secretbox rejects a modified tag`() {
          val key = DilarCrypto.b64UrlDecode("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
          val nonce = DilarCrypto.b64UrlDecode("ZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXp7")
          val sealed = DilarCrypto.b64UrlDecode("Ks_6td4LparSCgbzEj8fX2bQ9ahIlr2M049G4FXr2zhVxFfQioYqddV7J-Y")
          sealed[0] = (sealed[0].toInt() xor 1).toByte()
          assertFailsWith<DilarCryptoException> {
              DilarCrypto.openSecretBox(sealed, nonce, key)
          }
      }

      private fun hex(value: String): ByteArray =
          value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

      private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
  }
  ```

- [ ] **Step 3: Run the tests to verify they fail**

  Run the `testDebugUnitTest` command from **Global Constraints**.
  Expected: compilation fails with unresolved references to `DilarCrypto`.

- [ ] **Step 4: Implement the primitives in `DilarCrypto.kt`**

  Implement:

  - **Base64url:** manual 6-bit encoder/decoder using the URL-safe alphabet
    `A-Z a-z 0-9 - _`, no padding, tolerant of missing padding on decode.
    Do not use `android.util.Base64` or `java.util.Base64` (minSdk 23).
  - **HKDF-SHA256:** RFC 5869 extract/expand with `Mac.getInstance("HmacSHA256")`.
    Empty salt means 32 zero bytes. Expand in 32-byte blocks with
    `T(i) = HMAC(PRK, T(i-1) || info || i)`, stop at `length`.
  - **AES-GCM:** `Cipher.getInstance("AES/GCM/NoPadding")`,
    `GCMParameterSpec(128, iv)`, `SecretKeySpec(key, "AES")`, decrypt
    `ct || tag` in one call. Wrap `AEADBadTagException`/`GeneralSecurityException`
    in `DilarCryptoException`.
  - **XSalsa20-Poly1305:** port the standard NaCl secretbox open operation.
    Use the spec's layout and the Tink Apache-2.0
    `XSalsa20Poly1305`/`Salsa20`/`Poly1305` sources as the reference:
    HSalsa20 subkey from `key` and `nonce[0..16]`, Salsa20/20 stream from
    `nonce[16..24]`, first 32 keystream bytes are the Poly1305 key, ciphertext
    starts at offset 32, tag is the first 16 bytes. Compute Poly1305 over the
    ciphertext with the standard 16-byte block padding and final 1-bit block.
    Compare the tag in constant time and throw `DilarCryptoException` on
    mismatch before returning plaintext.

- [ ] **Step 5: Run the tests to verify they pass**

  Run the `testDebugUnitTest` command.
  Expected: all `DilarCryptoTest` tests PASS.

- [ ] **Step 6: Commit**

  ```powershell
  git add extensions/dilar/build.gradle.kts extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/DilarCrypto.kt extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarCryptoTest.kt
  git commit -m "feat(dilar): add crypto primitives"
  ```

---

### Task 2: Envelope and page-payload decryption

**Files:**
- Modify: `extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/DilarCrypto.kt`
- Modify: `extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarCryptoTest.kt`

**Interfaces:**
- Consumes: `DilarCrypto` primitives from Task 1.
- Produces:
  - `fun generateKeyPair(): KeyPair`
  - `fun publicKeyRaw(keyPair: KeyPair): ByteArray` (65-byte uncompressed P-256 point)
  - `fun openEnvelope(envelope: JSONObject, keyPair: KeyPair): JSONObject`
  - `fun openAssets(assetsEnc: JSONObject, passToken: String, mediaToken: String): JSONObject`

- [ ] **Step 1: Write the failing envelope/assets tests**

  Add to `DilarCryptoTest.kt` (and import `java.security.KeyFactory`,
  `java.security.KeyPair`, `java.security.spec.PKCS8EncodedKeySpec`,
  `java.security.spec.X509EncodedKeySpec`, and `org.json.JSONObject`):

  ```kotlin
  private val fixedKeyPair: KeyPair by lazy {
      val factory = KeyFactory.getInstance("EC")
      val private = factory.generatePrivate(
          PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(CLIENT_PRIVATE_PKCS8)),
      )
      val public = factory.generatePublic(
          X509EncodedKeySpec(java.util.Base64.getDecoder().decode(CLIENT_PUBLIC_X509)),
      )
      KeyPair(public, private)
  }

  @Test
  fun `opens scheme 17 envelope`() {
      val plain = DilarCrypto.openEnvelope(JSONObject(V17_ENVELOPE), fixedKeyPair)
      assertEquals("scheme17", plain.getString("kind"))
      assertEquals(2, plain.getJSONArray("pages").length())
  }

  @Test
  fun `opens scheme 1 envelope`() {
      val plain = DilarCrypto.openEnvelope(JSONObject(V1_ENVELOPE), fixedKeyPair)
      assertEquals(42, plain.getInt("value"))
  }

  @Test
  fun `opens assets_enc`() {
      val plain = DilarCrypto.openAssets(JSONObject(ASSETS_ENC), "test-pass-token", "test-media-token")
      assertEquals("233/168-test", plain.getString("storage_key"))
      assertEquals(2, plain.getJSONArray("pages").length())
  }

  @Test
  fun `derives the same public key as the vector`() {
      assertEquals(CLIENT_PUBLIC_RAW, DilarCrypto.b64UrlEncode(DilarCrypto.publicKeyRaw(fixedKeyPair)))
  }

  @Test
  fun `rejects an unsupported envelope version`() {
      val envelope = JSONObject(V17_ENVELOPE).put("v", 99)
      assertFailsWith<DilarCryptoException> {
          DilarCrypto.openEnvelope(envelope, fixedKeyPair)
      }
  }
  ```

  Add these constants at the bottom of the test class:

  ```kotlin
  private companion object {
      const val CLIENT_PRIVATE_PKCS8 =
          "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgAQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyChRANCAARRXD1uueOWuQTT/sp/VP3NDMHpl783XcpRWtCmw7QDX0U2vjpQ8xj7+aVHWQKiIVAr7w1X4IxTsswKVvF9n5NU"
      const val CLIENT_PUBLIC_X509 =
          "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEUVw9brnjlrkE0/7Kf1T9zQzB6Ze/N13KUVrQpsO0A19FNr46UPMY+/mlR1kCoiFQK+8NV+CMU7LMClbxfZ+TVA=="
      const val CLIENT_PUBLIC_RAW =
          "BFFcPW6545a5BNP-yn9U_c0MwemXvzddylFa0KbDtANfRTa-OlDzGPv5pUdZAqIhUCvvDVfgjFOyzApW8X2fk1Q"
      const val V17_ENVELOPE =
          """{"v":17,"e":1,"epk":"BB8UAUa_sbJR-E9N2-DUzc_Xev2YSpUg41eUAh-DErue7JlaCLH6dwTfPcwLUKlmUmP7dxH5X5-KRJxQluR8iSs","iv":"CgsMDQ4PEBESExQV","ct":"FGe9s3-6f9os08A3_f94DmqbG5_mi2JJqav_9M4YKwfiieWT8aKyve7u97FBRKBTaGioEvzX_rFH","tag":"KJYJ3W3BnBiAk9CSfbRzPg"}"""
      const val V1_ENVELOPE =
          """{"v":1,"e":1,"epk":"BB8UAUa_sbJR-E9N2-DUzc_Xev2YSpUg41eUAh-DErue7JlaCLH6dwTfPcwLUKlmUmP7dxH5X5-KRJxQluR8iSs","iv":"FBUWFxgZGhscHR4f","ct":"emWw77MyKGZjRqjdgAxG5vbP5LIDrnr22891i-Aa0jJdhEw3KnlI","tag":"M35EtwIc8DWFZoV9fM2-TA"}"""
      const val ASSETS_ENC =
          """{"v":1,"k":"f1","e":1,"s":"KCkqKywtLi8wMTIzNDU2Nw","iv":"PD0-P0BBQkNERUZH","ct":"p1lpWhJhWdKi1LIPRIHtJ_aSZsFixJky-DYK5SSHfwEX7Qn8iHcnfK0yAqUapkYKUVRvSvUGqRuk7D50gMyopifQhesP4pReeI5WFpA750uSPbXuHc3zRgPfyrma-l1contiipM5LfBSrSKb_gJIZEP-alFZyENUt6Op7Ckf6zjRB_j-HEjEfkAZrRxxhPgKUdIz56D8452biPG_aWmaGKsXnA","tag":"vCB9z4T-JFQKGyPoYxzLhg"}"""
  }
  ```

  Add imports: `java.security.KeyFactory`, `java.security.KeyPair`, `java.security.spec.PKCS8EncodedKeySpec`, `java.security.spec.X509EncodedKeySpec`, `org.json.JSONObject`.

- [ ] **Step 2: Run the tests to verify they fail**

  Run `:extensions:dilar:testDebugUnitTest`.
  Expected: compilation fails with unresolved `generateKeyPair`/`publicKeyRaw`/`openEnvelope`/`openAssets`.

- [ ] **Step 3: Implement the envelope and assets functions**

  Implement exactly the spec's formulas:

  - `generateKeyPair()`: `KeyPairGenerator.getInstance("EC")` with
    `ECGenParameterSpec("secp256r1")`.
  - `publicKeyRaw()`: `ECPublicKey.w.affineX/affineY` encoded as
    `0x04 || 32-byte X || 32-byte Y`; left-pad each coordinate to 32 bytes.
  - `openEnvelope()`: read `v`, `e`, `epk`, `iv`, `ct`, `tag`; decode
    base64url; `KeyAgreement.getInstance("ECDH")` with the client private key
    and `ECPublicKeySpec` built from the server point on `secp256r1`.
    - Scheme 17: the spec's `salt`, `digest`, `info`, 56-byte HKDF, then
      `openSecretBox(tag || ct, okm[32..56], okm[0..32])`.
    - Scheme 1: 32-byte HKDF with `clientRaw || serverRaw` and
      `dilar.response.ecies.v1|{flag}`, then `openAesGcm(key, iv, ct || tag)`.
    - Parse the plaintext as `JSONObject`; throw `DilarCryptoException` for an
      unknown version, malformed point, or bad tag.
  - `openAssets()`: 32-byte HKDF over `"$passToken|$mediaToken"` with
    `salt = b64UrlDecode(s)` and `info = "dilar.media.payload.v1|${e}"`, then
    `openAesGcm(key, iv, ct || tag)`; parse as `JSONObject`.

- [ ] **Step 4: Run the tests to verify they pass**

  Run `:extensions:dilar:testDebugUnitTest`.
  Expected: all crypto tests PASS.

- [ ] **Step 5: Commit**

  ```powershell
  git add extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/DilarCrypto.kt extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarCryptoTest.kt
  git commit -m "feat(dilar): add envelope and asset decryption"
  ```

---

### Task 3: Parsers and URL helpers

**Files:**
- Create: `extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/DilarParser.kt` (also declares `DilarException`)
- Create: `extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/DilarUrls.kt`
- Create: `extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarParserTest.kt`
- Create: `extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarUrlsTest.kt`

**Interfaces:**
- Consumes: `SManga`, `SChapter`, `MangasPage` from extensions-lib; `org.json`.
- Produces:
  - `internal data class DilarPage(val url: String, val order: Int)`
  - `internal data class PageAssets(val storageKey: String, val pages: List<DilarPage>)`
  - `internal class DilarException(message: String, val httpCode: Int? = null, cause: Throwable? = null) : Exception(message, cause)`
  - `internal class DilarParser(mangaFactory: () -> SManga = { SManga.create() }, chapterFactory: () -> SChapter = { SChapter.create() })` with the methods in the spec's **DilarParser** section.
  - `internal object DilarUrls`:
    - `fun manga(baseUrl: String, mangaUrl: String): String`
    - `fun chapter(baseUrl: String, chapterUrl: String): String`
    - `fun seriesId(mangaUrl: String): String`
    - `fun releaseId(readerUrl: String): String?`

- [ ] **Step 1: Write the failing parser tests**

  Create `DilarParserTest.kt` with test fakes for `SManga`/`SChapter` (the
  compileOnly stubs throw on `create()`):

  ```kotlin
  package eu.kanade.tachiyomi.extension.ar.dilar

  import eu.kanade.tachiyomi.source.model.SChapter
  import eu.kanade.tachiyomi.source.model.SManga
  import eu.kanade.tachiyomi.source.model.UpdateStrategy
  import kotlinx.serialization.json.JsonObject
  import org.json.JSONObject
  import kotlin.test.Test
  import kotlin.test.assertEquals
  import kotlin.test.assertFailsWith
  import kotlin.test.assertFalse
  import kotlin.test.assertTrue

  class DilarParserTest {
      private val parser = DilarParser({ TestManga() }, { TestChapter() })
      private val base = "https://dilar.tube"

      @Test
      fun `parses rankings and skips novels`() {
          val root = JSONObject(
              """{"topSeries":[
                {"id":"14105","title":"Violet Love Triangle","cover":"xxlarge-1.webp","summary":"ملخص","translation_status":"ongoing","seriesType":{"title":"مانهوا"},"categories":[{"name":"دراما"}],"staff":[{"name":"كاتب","Staff":{"role":"Author"}},{"name":"رسام","Staff":{"role":"Artist"}}]},
                {"id":"95","title":"رواية","seriesType":{"title":"رواية"}}
              ]}""",
          )
          val page = parser.parseRankings(root, base)
          assertEquals(1, page.mangas.size)
          assertFalse(page.hasNextPage)
          val manga = page.mangas.single()
          assertEquals("14105/Violet Love Triangle", manga.url)
          assertEquals("https://dilar.tube/uploads/manga/cover/14105/large_xxlarge-1.webp", manga.thumbnail_url)
          assertEquals("كاتب", manga.author)
          assertEquals("رسام", manga.artist)
          assertEquals("دراما", manga.genre)
          assertEquals(SManga.ONGOING, manga.status)
      }

      @Test
      fun `keeps a slash in a series title and extracts the id`() {
          val root = JSONObject(
              """{"currentPage":1,"totalPages":3,"series":[{"id":"6187","title":"A/B","cover":"img_2172.webp"}]}""",
          )
          val page = parser.parseSeriesPage(root, 1, base)
          assertTrue(page.hasNextPage)
          assertEquals("6187/A/B", page.mangas.single().url)
          assertEquals("6187", DilarUrls.seriesId(page.mangas.single().url))
      }

      @Test
      fun `parses search pagination`() {
          val root = JSONObject(
              """{"page":2,"perPage":24,"total":100,"totalPages":5,"rows":[{"id":"14169","title":"T","cover":"img.webp"}]}""",
          )
          val page = parser.parseSearch(root, 2, base)
          assertTrue(page.hasNextPage)
          assertEquals("14169/T", page.mangas.single().url)
          assertFalse(parser.parseSearch(root.put("page", 5), 5, base).hasNextPage)
      }

      @Test
      fun `parses chapters, hides app-only releases, and sorts descending`() {
          val root = JSONObject(
              """{"chapters":[
                {"chapter":"63.00","title":"","app_only":false,"releases":[
                  {"id":"20176","created_at":"2023-08-05T04:52:56.000Z","app_only":false,"app_only_until":null,"has_rev_link":false},
                  {"id":"999","created_at":"2023-08-05T04:52:56.000Z","app_only":true,"app_only_until":null,"has_rev_link":false},
                  {"id":"998","created_at":"2023-08-05T04:52:56.000Z","app_only":true,"app_only_until":"2020-01-01T00:00:00.000Z","has_rev_link":false},
                  {"id":"997","created_at":"2023-08-05T04:52:56.000Z","app_only":false,"app_only_until":null,"has_rev_link":true}
                ]},
                {"chapter":"62.00","title":"عنوان","app_only":true,"app_only_until":null,"releases":[{"id":"20175","created_at":"2023-08-05T04:52:56.000Z","app_only":false,"app_only_until":null,"has_rev_link":false}]},
                {"chapter":"61.00","title":"","app_only":true,"app_only_until":"2020-01-01T00:00:00.000Z","releases":[{"id":"20174","created_at":"2023-08-05T04:52:56.000Z","app_only":false,"app_only_until":null,"has_rev_link":false}]}
              ]}""",
          )
          val chapters = parser.parseChapters(root, "471/Title", 1691211176000L)
          assertEquals(3, chapters.size)
          assertEquals("471/Title/63#20176", chapters[0].url)
          assertEquals(63f, chapters[0].chapter_number)
          assertEquals("63", chapters[0].name)
          assertEquals(1691211176000L, chapters[0].date_upload)
          assertEquals("471/Title/63#998", chapters[1].url)
          assertEquals("471/Title/61#20174", chapters[2].url)
          assertEquals("61", chapters[2].name)
      }

      @Test
      fun `keeps the 1_6_2 number format and chapter title`() {
          val root = JSONObject(
              """{"chapters":[
                {"chapter":"12.00","title":"عنوان","app_only":false,"releases":[
                  {"id":"77","created_at":"2023-08-05T04:52:56.000Z","app_only":false,"app_only_until":null,"has_rev_link":false}
                ]}
              ]}""",
          )
          val chapters = parser.parseChapters(root, "471/A/B", 1691211176000L)
          assertEquals("471/A/B/12#77", chapters.single().url)
          assertEquals("12 - عنوان", chapters.single().name)
          assertEquals(12f, chapters.single().chapter_number)
      }

      @Test
      fun `sorts pages by order and prefers usable webp pages`() {
          val sorted = parser.parsePages(
              JSONObject(
                  """{"storage_key":"233/168-test","pages":[{"url":"2.webp","order":1},{"url":"1.webp","order":0}],"webp_pages":[]}""",
              ),
          )
          assertEquals(listOf("1.webp", "2.webp"), sorted.pages.map { it.url })

          val webp = parser.parsePages(
              JSONObject(
                  """{"storage_key":"233/x","pages":[{"url":"1.jpg","order":0}],"webp_pages":[{"url":"1.webp","order":0}]}""",
              ),
          )
          assertEquals("1.webp", webp.pages.single().url)
      }

      @Test
      fun `rejects unsupported page formats`() {
          assertFailsWith<DilarException> {
              parser.parsePages(JSONObject("""{"storage_key":"x","pages":[{"url":"1.webp","s2":"abc"}]}"""))
          }
          assertFailsWith<DilarException> {
              parser.parsePages(JSONObject("""{"storage_key":"x","pages":[{"url":"1.webp","dir":"lq"}]}"""))
          }
          assertFailsWith<DilarException> {
              parser.parsePages(JSONObject("""{"pages":[{"url":"1.webp"}]}"""))
          }
      }

      @Test
      fun `parses the site date format`() {
          assertEquals(1691211176000L, parser.parseDate("2023-08-05T04:52:56.000Z"))
          assertEquals(0L, parser.parseDate(""))
          assertEquals(0L, parser.parseDate("not a date"))
      }

      private class TestManga : SManga {
          override var url = ""
          override var title = ""
          override var thumbnail_url: String? = null
          override var artist: String? = null
          override var author: String? = null
          override var status = 0
          override var description: String? = null
          override var genre: String? = null
          override var update_strategy = UpdateStrategy.ALWAYS_UPDATE
          override var memo = JsonObject(emptyMap())
          override var initialized = false
      }

      private class TestChapter : SChapter {
          override var url = ""
          override var name = ""
          override var chapter_number = -1f
          override var scanlator: String? = null
          override var date_upload = 0L
          override var memo = JsonObject(emptyMap())
      }
  }
  ```

- [ ] **Step 2: Write the failing URL tests**

  Create `DilarUrlsTest.kt`:

  ```kotlin
  package eu.kanade.tachiyomi.extension.ar.dilar

  import kotlin.test.Test
  import kotlin.test.assertEquals

  class DilarUrlsTest {
      @Test
      fun `builds reader url and encodes arabic`() {
          assertEquals(
              "https://dilar.tube/reader/471/Title/63?release=20176",
              DilarUrls.chapter("https://dilar.tube", "471/Title/63#20176"),
          )
          assertEquals(
              "https://dilar.tube/reader/471/%D8%B9%D8%A7%D9%84%D9%85/63?release=20176",
              DilarUrls.chapter("https://dilar.tube", "471/عالم/63#20176"),
          )
          assertEquals(
              "https://dilar.tube/reader/471/A/B/63?release=20176",
              DilarUrls.chapter("https://dilar.tube", "471/A/B/63#20176"),
          )
      }

      @Test
      fun `extracts ids`() {
          assertEquals("471", DilarUrls.seriesId("471/Title/With/Slash"))
          assertEquals(
              "20176",
              DilarUrls.releaseId("https://dilar.tube/reader/471/Title/63?release=20176"),
          )
      }

      @Test
      fun `builds manga url`() {
          assertEquals(
              "https://dilar.tube/series/471/Title",
              DilarUrls.manga("https://dilar.tube", "471/Title"),
          )
      }
  }
  ```

- [ ] **Step 3: Run the tests to verify they fail**

  Run `:extensions:dilar:testDebugUnitTest`.
  Expected: compilation fails with unresolved `DilarParser`, `DilarUrls`, `DilarException`.

- [ ] **Step 4: Implement `DilarParser.kt` and `DilarUrls.kt`**

  `DilarParser` rules (from the spec):

  - `toSManga`: `url = "$id/$title"`; `thumbnail_url =
    coverUrl(baseUrl, id, cover)`; `description = summary` unless blank/null;
    `author`/`artist` from `staff[].Staff.role == "Author"/"Artist"`;
    `genre` from `categories[].name`; `status` maps
    `ongoing/completed/dropped/hiatus` to the `SManga` constants.
  - `parseRankings`: `topSeries`, skip `isNovel`, no next page.
  - `parseSeriesPage`: `series`, `hasNextPage = currentPage < totalPages`.
  - `parseSearch`: `rows`, `hasNextPage = page < totalPages` when
    `totalPages > 0`, else `total > page * perPage`.
  - `parseChapters`: the spec's app-only and `has_rev_link` rules, applied to
    both the chapterization and each release. Treat a missing, JSON-null,
    `"null"`, or blank `app_only_until` as no date; skip when `app_only` is
    true and the date is absent or in the future. Strip a trailing `.00` from
    `chapter` before building the URL or name, matching 1.6.2's library URLs.
    `url = "$mangaUrl/$number#$releaseId"`; `name = number` plus `" - $title"`
    when the title is non-blank (treat `"null"` as blank, as 1.6.2 does);
    `chapter_number = number.toFloatOrNull() ?: -1f`;
    `date_upload = parseDate(created_at)`; sort descending.
  - `parsePages`: choose `webp_pages` only when non-empty and the same length
    as `pages`; sort by `order` with index fallback; reject non-null `s2`/`fw`
    or `dir` other than `hq`/absent; require non-blank `storage_key`.
  - `parseDate`: the two `SimpleDateFormat` patterns with UTC; return `0L` on
    failure.
  - `isNovel`: `seriesType.title == "رواية"` or `series_type.title == "رواية"`.
  - `coverUrl`: `"$baseUrl/uploads/manga/cover/$seriesId/large_${cover.substringBeforeLast(".")}.webp"`,
    or `null` for blank/`"null"`.

  `DilarUrls`:

  - `manga`: `baseUrl.toHttpUrl().newBuilder().addPathSegment("series").addPathSegments(mangaUrl).build().toString()`.
  - `chapter`: parse `path = chapterUrl.substringBeforeLast("#")`,
    `release = chapterUrl.substringAfterLast("#")`; build
    `baseUrl.toHttpUrl().newBuilder().addPathSegment("reader").addPathSegments(path).addQueryParameter("release", release).build().toString()`.
  - `seriesId`: `mangaUrl.substringBefore("/")`.
  - `releaseId`: `readerUrl.toHttpUrlOrNull()?.queryParameter("release")`.

- [ ] **Step 5: Run the tests to verify they pass**

  Run `:extensions:dilar:testDebugUnitTest`.
  Expected: `DilarParserTest` and `DilarUrlsTest` PASS.

- [ ] **Step 6: Commit**

  ```powershell
  git add extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/DilarParser.kt extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/DilarUrls.kt extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarParserTest.kt extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarUrlsTest.kt
  git commit -m "feat(dilar): add parsers and url helpers"
  ```

---

### Task 4: Native API client and token cache

**Files:**
- Create: `extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/DilarClient.kt`
- Create: `extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarClientTest.kt`

**Interfaces:**
- Consumes: `DilarCrypto`, `DilarParser`, `DilarUrls`, `DilarException`, OkHttp.
- Produces:
  - `internal interface DilarApi` with `get(path, headers)`, `post(path, body, headers)`, `postAsync(path, body, headers)`.
  - `internal class OkHttpDilarApi(client: OkHttpClient, baseUrl: String) : DilarApi`.
  - `internal class DilarApiException(val code: Int, val body: String) : Exception("HTTP $code")`.
  - `internal data class CachedChapter(releaseId, seriesId, readerUrl, storageKey, pages, mediaToken, mediaTokenExpiresAt, passToken, passExpiresAt, fetchedAt)`.
  - `internal class DilarClient(api: DilarApi, baseUrl: String, now: () -> Long = System::currentTimeMillis, keyPair: KeyPair = DilarCrypto.generateKeyPair())` with `apiHeaders`, `imageHeaders`, `getJson`, `postJson`, `openChapter`, `freshImageUrl`, `markViewed`.

- [ ] **Step 1: Write the failing client tests**

  Create `DilarClientTest.kt` with a queue-backed fake API:

  ```kotlin
  package eu.kanade.tachiyomi.extension.ar.dilar

  import okhttp3.Headers
  import org.json.JSONObject
  import java.security.KeyFactory
  import java.security.KeyPair
  import java.security.spec.PKCS8EncodedKeySpec
  import java.security.spec.X509EncodedKeySpec
  import kotlin.test.Test
  import kotlin.test.assertEquals
  import kotlin.test.assertFailsWith
  import kotlin.test.assertTrue

  class DilarClientTest {
      private val now = 1_700_000_000_000L
      private val readerUrl = "https://dilar.tube/reader/471/Title/63?release=20176"

      private val fixedKeyPair: KeyPair by lazy {
          val factory = KeyFactory.getInstance("EC")
          val private = factory.generatePrivate(
              PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(CLIENT_PRIVATE_PKCS8)),
          )
          val public = factory.generatePublic(
              X509EncodedKeySpec(java.util.Base64.getDecoder().decode(CLIENT_PUBLIC_X509)),
          )
          KeyPair(public, private)
      }

      private fun client(fake: DilarApi, clock: () -> Long = { now }) =
          DilarClient(fake, "https://dilar.tube", clock, fixedKeyPair)

      @Test
      fun `opens a free-pass chapter and decrypts assets`() {
          val fake = FakeDilarApi()
          fake.enqueue("GET", "/api/chapters/20176", lockedJson())
          fake.enqueue("POST", "/api/chapters/20176/unlock/free", unlockJson())
          fake.enqueue("GET", "/api/chapters/20176", unlockedJson("test-media-token"))

          val chapter = client(fake).openChapter("20176", readerUrl)

          assertEquals(2, chapter.pages.size)
          assertEquals("233/168-test", chapter.storageKey)
          assertEquals("test-media-token", chapter.mediaToken)
          assertEquals(listOf("GET", "POST", "GET"), fake.calls.map { it.method })
          assertEquals("test-pass-token", fake.calls[2].headers["X-Unlock-Free-Chapter"])
      }

      @Test
      fun `uses top-level pages without unlocking`() {
          val fake = FakeDilarApi()
          fake.enqueue(
              "GET",
              "/api/chapters/20176",
              JSONObject(
                  """{"free_pass_required":false,"media_token":"m1","media_token_expires_in":600,"storage_key":"233/top","pages":[{"url":"1.webp","order":0}]}""",
              ),
          )

          val chapter = client(fake).openChapter("20176", readerUrl)

          assertEquals(1, chapter.pages.size)
          assertEquals(1, fake.calls.size)
      }

      @Test
      fun `unlocks once when assets are present without a pass flag`() {
          val fake = FakeDilarApi()
          fake.enqueue(
              "GET",
              "/api/chapters/20176",
              JSONObject(
                  """{"free_pass_required":false,"media_token":"test-media-token","media_token_expires_in":600,"assets_enc":$ASSETS_ENC}""",
              ),
          )
          fake.enqueue("POST", "/api/chapters/20176/unlock/free", unlockJson())
          fake.enqueue("GET", "/api/chapters/20176", unlockedJson("test-media-token"))

          val chapter = client(fake).openChapter("20176", readerUrl)

          assertEquals(2, chapter.pages.size)
          assertEquals(listOf("GET", "POST", "GET"), fake.calls.map { it.method })
      }

      @Test
      fun `falls back to an empty pass token when unlock is refused`() {
          val fake = FakeDilarApi()
          fake.enqueue(
              "GET",
              "/api/chapters/20176",
              JSONObject(
                  """{"free_pass_required":false,"media_token":"test-media-token","media_token_expires_in":600,"assets_enc":$EMPTY_ASSETS_ENC}""",
              ),
          )
          fake.fail("POST", "/api/chapters/20176/unlock/free", DilarApiException(403, """{"code":"GRANT_DISABLED"}"""))

          val chapter = client(fake).openChapter("20176", readerUrl)

          assertEquals("233/empty", chapter.storageKey)
      }

      @Test
      fun `cold cache refetches chapter and builds image url`() {
          val fake = FakeDilarApi()
          fake.enqueue("GET", "/api/chapters/20176", lockedJson())
          fake.enqueue("POST", "/api/chapters/20176/unlock/free", unlockJson())
          fake.enqueue("GET", "/api/chapters/20176", unlockedJson("test-media-token"))

          val url = client(fake).freshImageUrl(readerUrl, "1.webp")

          assertEquals(
              "https://dilar.tube/uploads/releases/233/168-test/hq/1.webp?t=test-media-token",
              url,
          )
      }

      @Test
      fun `accepts a full image url from an older page cache`() {
          val fake = FakeDilarApi()
          fake.enqueue("GET", "/api/chapters/20176", lockedJson())
          fake.enqueue("POST", "/api/chapters/20176/unlock/free", unlockJson())
          fake.enqueue("GET", "/api/chapters/20176", unlockedJson("test-media-token"))

          val url = client(fake).freshImageUrl(
              readerUrl,
              "https://dilar.tube/uploads/releases/old/old-key/hq/1.webp",
          )

          assertEquals(
              "https://dilar.tube/uploads/releases/233/168-test/hq/1.webp?t=test-media-token",
              url,
          )
      }

      @Test
      fun `refreshes media token within sixty seconds of expiry`() {
          var clock = now
          val fake = FakeDilarApi()
          fake.enqueue("GET", "/api/chapters/20176", lockedJson(ttl = 120))
          fake.enqueue("POST", "/api/chapters/20176/unlock/free", unlockJson())
          fake.enqueue("GET", "/api/chapters/20176", unlockedTopLevelJson("m1", ttl = 120))
          val client = client(fake) { clock }

          assertEquals("m1", client.openChapter("20176", readerUrl).mediaToken)
          clock += 61_000

          fake.enqueue("GET", "/api/chapters/20176", lockedJson(ttl = 120))
          fake.enqueue("GET", "/api/chapters/20176", unlockedTopLevelJson("m2", ttl = 120))
          val url = client.freshImageUrl(readerUrl, "1.webp")

          assertEquals("test-pass-token", fake.calls[3].headers["X-Unlock-Free-Chapter"])
          assertTrue(url.endsWith("?t=m2"))
      }

      @Test
      fun `api headers include a p256 public key`() {
          val headers = client(FakeDilarApi()).apiHeaders()
          assertEquals("desktop", headers["X-Client-Form"])
          val raw = DilarCrypto.b64UrlDecode(headers["X-DH-Pub"]!!)
          assertEquals(65, raw.size)
          assertEquals(0x04.toByte(), raw[0])
      }

      @Test
      fun `decrypts an envelope response before returning it`() {
          val fake = FakeDilarApi()
          fake.enqueue("GET", "/api/ping", JSONObject(V17_ENVELOPE))

          val json = client(fake).getJson("/api/ping")

          assertEquals(true, json.getBoolean("ok"))
          assertEquals("scheme17", json.getString("kind"))
      }

      @Test
      fun `image headers use image accept and reader referer`() {
          val headers = client(FakeDilarApi()).imageHeaders(readerUrl)
          assertTrue(headers["Accept"]!!.startsWith("image/"))
          assertEquals(readerUrl, headers["Referer"])
          assertEquals(null, headers["X-DH-Pub"])
      }

      @Test
      fun `maps rate limiting to arabic`() {
          val fake = FakeDilarApi()
          fake.fail("GET", "/api/chapters/20176", DilarApiException(429, """{"code":"RATE_LIMITED"}"""))
          val error = assertFailsWith<DilarException> {
              client(fake).openChapter("20176", readerUrl)
          }
          assertEquals("تم تجاوز الحد. انتظر قليلًا ثم أعد المحاولة.", error.message)
      }

      @Test
      fun `maps a missing chapter to arabic`() {
          val fake = FakeDilarApi()
          fake.fail("GET", "/api/chapters/20176", DilarApiException(404, """{"code":"NOT_FOUND"}"""))
          val error = assertFailsWith<DilarException> {
              client(fake).openChapter("20176", readerUrl)
          }
          assertEquals("الفصل غير متوفر.", error.message)
      }

      @Test
      fun `maps an html block page to a network error`() {
          val fake = FakeDilarApi()
          fake.fail("GET", "/api/chapters/20176", DilarApiException(403, "<html>blocked</html>"))
          val error = assertFailsWith<DilarException> {
              client(fake).openChapter("20176", readerUrl)
          }
          assertEquals("تعذر الاتصال بالموقع. أعد المحاولة.", error.message)
      }

      @Test
      fun `mark viewed posts asynchronously`() {
          val fake = FakeDilarApi()
          client(fake).markViewed("20176")
          assertEquals("POST_ASYNC", fake.calls.single().method)
          assertEquals("/api/chapters/20176/view", fake.calls.single().path)
          assertEquals("{}", fake.calls.single().body)
      }

      private fun lockedJson(ttl: Long = 600) = JSONObject(
          """{"free_pass_required":true,"media_token":"locked","media_token_expires_in":$ttl}""",
      )

      private fun unlockJson() = JSONObject(
          """{"token":"test-pass-token","expires_at":${now + 1_800_000},"ttl_seconds":1800}""",
      )

      private fun unlockedJson(mediaToken: String, ttl: Long = 600) = JSONObject(
          """{"series_id":"471","media_token":"$mediaToken","media_token_expires_in":$ttl,"assets_enc":$ASSETS_ENC}""",
      )

      private fun unlockedTopLevelJson(mediaToken: String, ttl: Long = 600) = JSONObject(
          """{"series_id":"471","media_token":"$mediaToken","media_token_expires_in":$ttl,"storage_key":"233/168-test","pages":[{"url":"1.webp","order":0}]}""",
      )

      private companion object {
          const val CLIENT_PRIVATE_PKCS8 =
              "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgAQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyChRANCAARRXD1uueOWuQTT/sp/VP3NDMHpl783XcpRWtCmw7QDX0U2vjpQ8xj7+aVHWQKiIVAr7w1X4IxTsswKVvF9n5NU"
          const val CLIENT_PUBLIC_X509 =
              "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEUVw9brnjlrkE0/7Kf1T9zQzB6Ze/N13KUVrQpsO0A19FNr46UPMY+/mlR1kCoiFQK+8NV+CMU7LMClbxfZ+TVA=="
          const val V17_ENVELOPE =
              """{"v":17,"e":1,"epk":"BB8UAUa_sbJR-E9N2-DUzc_Xev2YSpUg41eUAh-DErue7JlaCLH6dwTfPcwLUKlmUmP7dxH5X5-KRJxQluR8iSs","iv":"CgsMDQ4PEBESExQV","ct":"FGe9s3-6f9os08A3_f94DmqbG5_mi2JJqav_9M4YKwfiieWT8aKyve7u97FBRKBTaGioEvzX_rFH","tag":"KJYJ3W3BnBiAk9CSfbRzPg"}"""
          const val ASSETS_ENC =
              """{"v":1,"k":"f1","e":1,"s":"KCkqKywtLi8wMTIzNDU2Nw","iv":"PD0-P0BBQkNERUZH","ct":"p1lpWhJhWdKi1LIPRIHtJ_aSZsFixJky-DYK5SSHfwEX7Qn8iHcnfK0yAqUapkYKUVRvSvUGqRuk7D50gMyopifQhesP4pReeI5WFpA750uSPbXuHc3zRgPfyrma-l1contiipM5LfBSrSKb_gJIZEP-alFZyENUt6Op7Ckf6zjRB_j-HEjEfkAZrRxxhPgKUdIz56D8452biPG_aWmaGKsXnA","tag":"vCB9z4T-JFQKGyPoYxzLhg"}"""
          const val EMPTY_ASSETS_ENC =
              """{"v":1,"k":"f1","e":1,"s":"KCkqKywtLi8wMTIzNDU2Nw","iv":"PD0-P0BBQkNERUZH","ct":"MMRQsiquCdoQFzBD845B9QuIoSff-ZdQDoE1kjoz935rH8qT9yl0lhA4wjv065K8hsGzmKTiHTIu4CnL4LeQ4CVG2yGX_MYNIjex6zMnxok","tag":"3XMMm0PzqMuDSkE0kiagYQ"}"""
      }
  }

  private class FakeDilarApi : DilarApi {
      data class Call(val method: String, val path: String, val headers: Headers, val body: String?)

      val calls = mutableListOf<Call>()
      private val responses = mutableMapOf<String, ArrayDeque<JSONObject>>()
      private val failures = mutableMapOf<String, DilarApiException>()

      fun enqueue(method: String, path: String, json: JSONObject) {
          responses.getOrPut("$method $path") { ArrayDeque() }.addLast(json)
      }

      fun fail(method: String, path: String, error: DilarApiException) {
          failures["$method $path"] = error
      }

      override fun get(path: String, headers: Headers): JSONObject =
          next("GET", path, headers, null)

      override fun post(path: String, body: JSONObject, headers: Headers): JSONObject =
          next("POST", path, headers, body.toString())

      override fun postAsync(path: String, body: JSONObject, headers: Headers) {
          calls += Call("POST_ASYNC", path, headers, body.toString())
      }

      private fun next(method: String, path: String, headers: Headers, body: String?): JSONObject {
          calls += Call(method, path, headers, body)
          failures["$method $path"]?.let { throw it }
          return responses["$method $path"]?.removeFirstOrNull()
              ?: throw DilarApiException(404, """{"code":"NOT_FOUND"}""")
      }
  }
  ```

- [ ] **Step 2: Run the tests to verify they fail**

  Run `:extensions:dilar:testDebugUnitTest`.
  Expected: compilation fails with unresolved `DilarClient`, `DilarApi`, `CachedChapter`, `DilarApiException`.

- [ ] **Step 3: Implement `DilarClient.kt`**

  Implement:

  - `DilarApi` interface and `OkHttpDilarApi`:
    - `get`/`post` use `client.newCall(request).execute()`, read the body, and
      throw `DilarApiException(response.code, text)` on a non-2xx response.
    - `postAsync` uses `enqueue` and closes the response in `onResponse`;
      ignore failures.
    - JSON media type `application/json; charset=utf-8`.
  - `DilarClient`:
    - `apiHeaders()` and `imageHeaders(referer)` with the exact constants from
      **Global Constraints**.
    - `getJson`/`postJson` and a private `requestJson(method, path, body,
      extraHeaders)` are the mapped API entry points. `requestJson` starts from
      `apiHeaders()`, adds `extraHeaders`, and calls the transport. If the
      returned object has `v`, `e`, `epk`, `iv`, `ct`, and `tag`, decrypt it
      with `DilarCrypto.openEnvelope(raw, keyPair)`; plain JSON passes through.
      Catch `DilarApiException` and call `fail`, which maps
      `UNLOCK_REQUIRED`/`FREE_PASS_REQUIRED`, `RATE_LIMITED`/429,
      `NOT_FOUND`/404, `GRANT_DISABLED`, `SCHEME_UNSUPPORTED`, app-exclusive
      codes, and everything else to the spec's Arabic messages. A non-JSON
      response body (an HTML block page) maps to
      `تعذر الاتصال بالموقع. أعد المحاولة.` A `DilarCryptoException` from the
      envelope maps to `تعذر فك تشفير صفحات الفصل. حدّث الإضافة.` Throw
      `DilarException(message, error.code, error)`.
    - Use one private `loadChapter(releaseId, readerUrl, minMediaTtlMs)`.
      `openChapter` passes `30_000`; `freshImageUrl` passes `60_000`. It checks
      the cache under `synchronized(lock)`, returns a cached entry only when its
      pages are non-empty and
      `mediaTokenExpiresAt - now() > minMediaTtlMs`, otherwise fetches and
      refreshes. Evict entries older than 30 minutes and keep at most 8.
      `openChapter` is blocking; `Dilar` wraps it in
      `Dispatchers.IO`.
    - In `loadChapter`, send a valid cached pass token as
      `X-Unlock-Free-Chapter` on the first chapter GET. If the response still
      has `free_pass_required: true`, unlock when the pass token is missing or
      expired, then re-fetch once with the token. If the re-fetch is still
      locked, throw the free-pass error. If `free_pass_required` is
      false but `assets_enc` is present, try unlock once when no valid pass token
      exists; on a 403/`GRANT_DISABLED` refusal, decrypt that same response with
      `passToken = ""` instead of re-fetching. Any other unlock error is mapped.
      Attempt the unlock through `api.post` (not the mapped `postJson`) so the
      raw 403/`GRANT_DISABLED` refusal is visible before mapping. If
      `free_pass_required` is false and top-level pages are present, use them
      without unlocking.
    - Parse the decrypted assets with `DilarParser.parsePages`. The chapter
      response's own `storage_key` is `null` after unlock, so `storageKey` and
      `pages` come from the decrypted payload. For top-level pages, use the
      response's `storage_key` and `pages`.
    - Pass-token expiry: `expires_at` first, then `ttl_seconds`, then 1800 s.
    - Media-token expiry: `media_token_expires_in` (default 300), refresh 60 s
      early; 0/negative means refresh immediately.
    - On a cached pass token that yields 401/403, unlock once and retry the
      chapter fetch.
    - `loadChapter` catches `DilarCryptoException` and throws
      `DilarException("تعذر فك تشفير صفحات الفصل. حدّث الإضافة.", cause = error)`,
      so both `openChapter` and `freshImageUrl` map crypto failures.
    - `freshImageUrl` parses the release id with `DilarUrls.releaseId` (throw
      the page error if absent); on a cache miss or a media token within 60 s of
      expiry, calls `loadChapter(..., 60_000)`. Accept either the raw page asset
      path (`1.webp`) or a full `/uploads/...` URL from a 1.6.2 page cache: for a
      full URL use `toHttpUrlOrNull()?.pathSegments?.lastOrNull()`; for a raw
      path strip `?`/`#` and leading slashes. Build
      `/uploads/releases/{storageKey}/hq/{imagePath}?t={mediaToken}` with
      `HttpUrl.Builder`/`addPathSegments`. Throw
      `DilarException("تعذر تحميل الصفحة. أعد المحاولة.")` when the page path
      is blank.
    - `markViewed` calls `api.postAsync("/api/chapters/$releaseId/view", JSONObject(), apiHeaders())`
      inside `runCatching`.

- [ ] **Step 4: Run the tests to verify they pass**

  Run `:extensions:dilar:testDebugUnitTest`.
  Expected: all client tests PASS.

- [ ] **Step 5: Commit**

  ```powershell
  git add extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/DilarClient.kt extensions/dilar/test/eu/kanade/tachiyomi/extension/ar/dilar/DilarClientTest.kt
  git commit -m "feat(dilar): add native api client and token cache"
  ```

---

### Task 5: Rewrite `Dilar` and remove the WebViews

**Files:**
- Modify: `extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/Dilar.kt`
- Delete: `extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/ApiWebView.kt`
- Delete: `extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/ReaderWebView.kt`

**Interfaces:**
- Consumes: `DilarClient`, `OkHttpDilarApi`, `DilarParser`, `DilarUrls`, `DilarException`.
- Produces: the final `Dilar : HttpSource` with the same public identity and URL format.

- [ ] **Step 1: Rewrite `Dilar.kt`**

  Keep the class identity and filters; replace the body with (add
  `kotlinx.coroutines.Dispatchers` and `kotlinx.coroutines.withContext` to the
  imports):

  ```kotlin
  class Dilar : HttpSource() {
      override val name = "Dilar"
      override val baseUrl = "https://dilar.tube"
      override val lang = "ar"
      override val supportsLatest = true
      override val versionId = 2

      private val parser = DilarParser()
      private val api by lazy { DilarClient(OkHttpDilarApi(client, baseUrl), baseUrl) }

      override fun headersBuilder(): Headers.Builder = api.apiHeaders().newBuilder()

      override suspend fun getPopularManga(page: Int): MangasPage = withContext(Dispatchers.IO) {
          parser.parseRankings(api.getJson("/api/rankings"), baseUrl)
      }

      override suspend fun getLatestUpdates(page: Int): MangasPage = withContext(Dispatchers.IO) {
          parser.parseSeriesPage(api.getJson("/api/series?page=$page"), page, baseUrl)
      }

      override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
          withContext(Dispatchers.IO) {
              parser.parseSearch(api.postJson("/api/search/filter", searchBody(page, query, filters)), page, baseUrl)
          }

      override suspend fun getMangaUpdate(
          manga: SManga,
          chapters: List<SChapter>,
          fetchDetails: Boolean,
          fetchChapters: Boolean,
      ): SMangaUpdate = withContext(Dispatchers.IO) {
          if (!fetchDetails && !fetchChapters) return@withContext SMangaUpdate(manga, chapters)
          val id = DilarUrls.seriesId(manga.url)
          val updatedManga = if (fetchDetails) parser.toSManga(api.getJson("/api/series/$id"), baseUrl) else manga
          val updatedChapters = if (fetchChapters) {
              parser.parseChapters(api.getJson("/api/series/$id/chapters"), updatedManga.url, System.currentTimeMillis())
          } else {
              chapters
          }
          SMangaUpdate(updatedManga, updatedChapters)
      }

      override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
          val releaseId = chapter.url.substringAfterLast("#")
          val readerUrl = DilarUrls.chapter(baseUrl, chapter.url)
          val cached = api.openChapter(releaseId, readerUrl)
          api.markViewed(releaseId)
          cached.pages.mapIndexed { index, page ->
              Page(index, url = cached.readerUrl, imageUrl = page.url)
          }
      }

      override fun imageRequest(page: Page): Request {
          val readerUrl = page.url
          val imagePath = page.imageUrl ?: throw DilarException("تعذر تحميل الصفحة. أعد المحاولة.")
          return GET(api.freshImageUrl(readerUrl, imagePath), api.imageHeaders(readerUrl))
      }

      override fun getMangaUrl(manga: SManga): String = DilarUrls.manga(baseUrl, manga.url)

      override fun getChapterUrl(chapter: SChapter): String = DilarUrls.chapter(baseUrl, chapter.url)

      override fun getFilterList(): FilterList {
          // unchanged from the current file
      }

      private fun searchBody(page: Int, query: String, filters: FilterList): JSONObject {
          // unchanged from the current getSearchManga body: TypeFilter,
          // CategoryFilter, StoryStatusFilter, TranslationStatusFilter,
          // OneshotFilter, Over17Filter, NOVEL_TYPE = "99".
      }

      private companion object {
          const val NOVEL_TYPE = "99"
          val CATEGORY_GROUPS = listOf(/* unchanged */)
      }
  }
  ```

  Move `parseDate`, `toSManga`, `parseChapters`, `isNovel`, and the
  `DATE_PATTERNS` out of `Dilar.kt`; they now live in `DilarParser`. Keep
  `includeExclude` and `searchBody` in `Dilar.kt`. Remove `DilarCookies`,
  `DILAR_USER_AGENT`, `pageRefreshLock`, `freshPages`, `stripMediaToken`, and
  the `toHttpUrl` import.

- [ ] **Step 2: Delete the WebView files**

  ```powershell
  Remove-Item extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/ApiWebView.kt
  Remove-Item extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/ReaderWebView.kt
  ```

- [ ] **Step 3: Verify no WebView references remain**

  Run:

  ```powershell
  Get-ChildItem extensions/dilar/src -Recurse -Filter *.kt | Select-String -Pattern "WebView|android.webkit|ApiWebView|ReaderWebView"
  ```

  Expected: no output.

- [ ] **Step 4: Build and run all unit tests**

  Run both commands from **Global Constraints**.
  Expected: `:extensions:dilar:testDebugUnitTest` PASS and
  `:extensions:dilar:assembleDebug` BUILD SUCCESSFUL.

- [ ] **Step 5: Commit**

  ```powershell
  git add extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/Dilar.kt extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/ApiWebView.kt extensions/dilar/src/eu/kanade/tachiyomi/extension/ar/dilar/ReaderWebView.kt
  git commit -m "feat(dilar): replace WebViews with native source"
  ```

---

### Task 6: Release 1.7.0, docs, packaging, and live verification

**Files:**
- Modify: `extensions/dilar/build.gradle.kts`
- Modify: `README.md`
- Modify: `scripts/package_repo.py`

**Interfaces:**
- Consumes: the finished source.
- Produces: a 1.7.0 debug APK, updated repo metadata, and a live-verified chapter flow.

- [ ] **Step 1: Bump the version**

  In `extensions/dilar/build.gradle.kts`:

  ```kotlin
  versionCode = 3
  versionName = "1.7.0"
  ```

  In `scripts/package_repo.py`, the Dilar entry:

  ```python
  "version": "1.7.0",
  "code": 3,
  ```

- [ ] **Step 2: Update the README**

  Replace the Dilar note with:

  ```markdown
  > **Dilar:** the site's API and reader are now handled natively. Chapter
  > pages are decrypted in the extension, images and downloads go through
  > Mihon normally, and the short-lived media token is refreshed
  > automatically. Chapters marked app-only are hidden until the site makes
  > them available on the web.
  ```

  Add this changelog entry above `### Dilar 1.6.2` (keep the older entries):

  ```markdown
  ### Dilar 1.7.0

  - Replaced the offscreen WebViews with a native implementation of the
    site's API and response encryption. Browsing, search, chapter lists, and
    reading no longer need a WebView.
  - Chapter page lists are decrypted natively. Images and downloads use
    Mihon's normal request path.
  - Media tokens are refreshed on demand, including after the page list has
    been restored from Mihon's cache.
  - App-only chapters are hidden until the site releases them on the web.
  - Removed the WebView API and reader helpers.
  ```

- [ ] **Step 3: Run the full test and build**

  Run both commands from **Global Constraints**.
  Expected: all unit tests PASS; `assembleDebug` succeeds.

- [ ] **Step 4: Re-run the live reference probe**

  Run:

  ```powershell
  $env:PYTHONIOENCODING='utf-8'
  python "D:\Temp\opencode\dilar\probe.py"
  ```

  Expected: `/api/chapters/20176` unlocks, `assets_enc` opens, and the output
  shows **10 pages** with `storage_key = 233/168-202112130441430233FKGR41EDJ`.

- [ ] **Step 5: Re-run the OkHttp 5.4.0 image-gate probe**

  Run:

  ```powershell
  $env:PYTHONIOENCODING='utf-8'
  python "D:\Temp\opencode\dilar\probe_okhttp5.py"
  ```

  Expected: `full` mode prints `status=200 type=image/webp` over `h2`;
  `noaccept` and `http1` print `403`. If the headers changed, fix
  `imageHeaders` before continuing.

- [ ] **Step 6: Manual Mihon smoke test**

  Install the debug APK from
  `extensions/dilar/build/outputs/apk/debug/` on a device/emulator with Mihon
  installed. If no device is available, report the APK path and stop here.

  Verify:
  1. Popular, latest, and search load; filters submit.
  2. Open The Villainess Reverses the Hourglass chapter 63 and confirm 10 pages.
  3. Open a second chapter and a chapter from another series.
  4. Download a chapter; open the CBZ and confirm the images are readable.
  5. Leave a chapter open past the media-token TTL and confirm the next page
     still loads.
  6. Confirm app-only chapters are absent from the chapter list.

- [ ] **Step 7: Commit**

  ```powershell
  git add extensions/dilar/build.gradle.kts README.md scripts/package_repo.py
  git commit -m "chore(dilar): release 1.7.0"
  ```

---

## Self-Review

- **Spec coverage:** every spec section maps to a task — crypto primitives
  (Task 1), envelopes/assets (Task 2), parser/URLs (Task 3), client/token
  cache/errors (Task 4), `Dilar`/WebView removal (Task 5), version/docs/live
  verification (Task 6). Cold cache, OkHttp 5.4.0, and the free-pass-false
  branch are covered by Task 4 tests and the spec's verified facts.
- **Type consistency:** `DilarPage`, `PageAssets`, `CachedChapter`,
  `DilarException`, `DilarApi`, and the parser/client method names are used
  with the same signatures in every task.
- **Review Focus:** each of the seven lines has an owning test named in Task 3
  or Task 4.
