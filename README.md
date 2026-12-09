# Mihon / Tachiyomi Arabic extensions

Eight Arabic manga sources packaged as Mihon/Tachiyomi extensions.

**Website:** [bilalmesk.github.io/mihon-extensions](https://bilalmesk.github.io/mihon-extensions/) — landing page with install instructions and the source list.

| Source | Website | Package |
| --- | --- | --- |
| UniManga | https://unimanga.net | `eu.kanade.tachiyomi.extension.ar.unimanga` |
| MangaArabi | https://mangarabi.com | `eu.kanade.tachiyomi.extension.ar.mangarabi` |
| MangaCool | https://mangacool.net | `eu.kanade.tachiyomi.extension.ar.mangacool` |
| ProChan | https://procomic.net | `eu.kanade.tachiyomi.extension.ar.prochan` |
| Azora | https://azorafly.com | `eu.kanade.tachiyomi.extension.ar.azora` |
| MangaSwat | https://meshmanga.com | `eu.kanade.tachiyomi.extension.ar.mangaswat` |
| Team X | https://olympustaff.com | `eu.kanade.tachiyomi.extension.ar.teamx` |
| Dilar | https://dilar.tube | `eu.kanade.tachiyomi.extension.ar.dilar` |

All sources use extension API `1.6` (Mihon 0.19+/Tachiyomi 1.6 style suspend API).

## Install from the repository

1. Open **Mihon → Settings → Browse → Extension repos**.
2. Add this URL:

   ```
   https://raw.githubusercontent.com/Bilalmesk/mihon-extensions/repo/index.min.json
   ```

3. Open **Browse → Extensions**, refresh, and install the sources you want.

Direct APKs are in the `repo` branch under `apk/`.

> **Replacing official Keiyoushi builds:** Azora, MangaSwat, Team X, and Dilar
> use the same source ids as the official builds, but they are signed with this
> repository's key. Android will not update an official build in place:
> uninstall the official extension first. Library entries and reading
> progress are kept and relink to the new source.

> **Dilar:** the site's API and reader are now handled natively. Chapter
> pages are decrypted in the extension, images and downloads go through
> Mihon normally, and the short-lived media token is refreshed
> automatically. Chapters marked app-only are hidden until the site makes
> them available on the web.

> **HentaiLek removed:** the 18+ HentaiLek source is no longer built, indexed,
> or shipped by this repository. The source remains in git history only.

> **Signing key:** 1.6.4 is signed with the original key. If you installed
> 1.6.3, uninstall it first because it used a temporary key. Users on 1.6.2 or
> earlier can update normally.

> **ProChan package change:** this repo no longer ships the old
> `eu.kanade.tachiyomi.extension.ar.procomic` package. If you installed the
> old Manga Pro/ProChan or Keiyoushi ProComic extension, uninstall or disable
> it before installing ProChan, so Mihon does not show two sources for the
> same site.

## Changelog

### Dilar 1.6.7

- Republished the native implementation below with version code 4. The
  visible version is `1.6.7` because Mihon's legacy index derives the
  extension API version from the version name; `1.7.0` made it compare
  against API `1.7` and keep offering the same update. The code is unchanged.
- Replaced the offscreen WebViews with a native implementation of the
  site's API and response encryption. Browsing, search, chapter lists, and
  reading no longer need a WebView.
- Chapter page lists are decrypted natively. Images and downloads use
  Mihon's normal request path.
- Media tokens are refreshed on demand, including after the page list has
  been restored from Mihon's cache.
- App-only chapters are hidden until the site releases them on the web.
- Removed the WebView API and reader helpers.

### Dilar 1.6.2

- Reader pages are read from the reader's React data as soon as the page
  mounts, instead of scrolling through every page image. Chapters open much
  faster and use far less data.
- Page images use the site's browser referer and fetch headers. Media tokens
  are refreshed automatically, fixing HTTP 403 after the five-minute token
  lifetime.
- Page lists are cached for three minutes, so reopening a chapter does not
  reload the reader.
- Page URLs are stored without their media token, so Mihon's image cache stays
  valid across sessions.

### Dilar 1.6.1

- Added Dilar (`dilar.tube`) as an Arabic source, using the same source id as
  the official Keiyoushi build so existing library entries relink.
- Browse, latest, search, filters, chapters, and reading are supported.
- The site serves its API and reader pages only to Chromium, so both use an
  offscreen WebView; page URLs are read from the rendered reader and loaded
  through Mihon normally.
- Image URLs carry short-lived media tokens. Refresh the chapter if images
  fail after it has been open for a long time.

### UniManga 1.6.5 / MangaCool 1.6.6

- MangaCool: the reader's Turnstile + proof-of-work gate is now handled by an
  offscreen WebView, so the site's own JavaScript loads the pages. Reading and
  downloads work again.
- UniManga: chapter pages are protected by an interactive Cloudflare
  challenge. The source now fails fast with a clear message instead of
  hanging; press **Open in WebView**, complete the check once, then **Retry**.

### MangaArabi 1.6.6

- Fixed chapter names ending in `- null` when the backend returns a JSON
  `null` title. Affected chapters now show just `الفصل <number>`.
- Removed **MangaArabia** as a duplicate. Both sources used the same
  `api.mangarabi.com` backend, so `MangaArabi` is now the only source for the
  site. Migrate any MangaArabia library entries to MangaArabi before
  uninstalling it.

### Azora 1.6.1, MangaSwat 1.6.1, Team X 1.6.1

- Added Azora (`azorafly.com`), MangaSwat (`meshmanga.com`), and Team X
  (`olympustaff.com`) as Arabic sources, ported to the 1.6 suspend API.
- Removed HentaiLek (18+) from the repository. It is no longer built,
  indexed, or shipped. The source remains in git history only.
- Source ids match the official Keiyoushi builds, so existing library
  entries relink after installing these APKs.

### 1.6.18

- ProChan: added the full category filter. All 37 site categories are shown,
  fetched live from the site with a complete fallback list. Each category is
  tri-state (include / exclude / ignore) and works together with text search.
  The feed ignores genre query parameters, so filtering scans pages lazily.

### 1.6.16

- ProChan: use the desktop app cover when the mobile cover is empty. Some
  series/manhwa only expose the desktop URL, so their icons returned 403 and
  never loaded. Existing library entries need one metadata refresh to pick up
  the new cover URL.

### 1.6.15

- ProChan: include the deferred response's own public images (usually the
  pages immediately after the 3 app-rendered pages). This fixes the missing
  page after page 3 and the shifted protected pages.
- ProChan: sign raw CDN public images with the chapter pass, matching the
  web reader, so those pages load instead of returning 403.

### 1.6.5

- MangaCool: updated the reader proof salt after the site rotated it. Page
  loading works again.
- MangaArabi: updated the reader server-action IDs and keep the more complete
  page list from the server-rendered HTML or the action response.
- MangaArabia: `mangarabia.com` now redirects to `mangarabi.com` and the old
  API host no longer resolves. The source now uses the merged backend, so
  existing library entries keep working. Also fixed the garbled Arabic
  chapter names.

### 1.6.14

- ProChan: keep the companion `newInstance` failure visible instead of
  letting the outer-class fallback overwrite it with a generic error.

### 1.6.13

- ProChan: `Open in WebView` on a failed page now composes that page from
  its AVIF pieces inside Chromium. This bypasses Mihon's image decoder
  completely, so it works even when local decoding fails. The pieces are
  proxied through the loopback helper with the required referrer.
- ProChan: old cached loopback page URLs from 1.6.11/1.6.12 are still
  accepted and redirect into the new composer.
- ProChan: decoder failures now include the real native/reflection cause.

### 1.6.12

- ProChan: start the exact-page WebView fallback when the source is created,
  off the main thread. This keeps already-cached loopback page URLs working
  after reopening Mihon.

### 1.6.11

- ProChan: fixed AVIF page decoding in Mihon. The host decoder's factory is
  on `tachiyomi.decoder.ImageDecoder.Companion` (field `Companion`), not on
  `INSTANCE` or the outer class. All known signatures are still probed.
- ProChan: `Open in WebView` on a failed page now shows that exact page.
  The website reader has no page URL parameter, so protected pages are served
  by a loopback-only fallback page that uses the same renderer.
- ProChan: decoder errors now include the platform and BitmapFactory
  fallback failures too.

### 1.6.10

- ProChan: fixed Mihon showing a permanent pending update. Mihon derives the
  extension-lib version from the first two parts of the version name, so
  `1.7.x` was read as ext-lib `1.7` while the APK declares `1.6`. That made
  every installed copy look out of date forever. Version names now stay on
  `1.6.x`; versionCode 9 replaces 1.7.2. This is a version-name correction,
  not a downgrade.

### 1.7.2

- ProChan: include HTTP error bodies in page/deferred errors, and pause
  briefly before retrying after a 403 so batch downloads do not hit the
  reader's short rate limit.

### 1.7.1

- ProChan: use the reader page's own media token before the Android token,
  and only refresh the Android token if the page token fails. This reduces
  HTTP 403 during downloads.
- ProChan: probe all Mihon/Tachiyomi host-decoder signatures and include the
  failing decoder names in the error if decoding still fails.

### 1.7.0

- ProChan: fixed the host decoder reflection for Mihon. Mihon's
  `tachiyomi.decoder.ImageDecoder` exposes its factory on a companion object
  with extra default arguments; the previous call used the wrong signature.
  This is the decoder that actually decodes AVIF on Samsung/Android 14.

### 1.6.9

- ProChan: added Tachiyomi/Mihon HDR frame decoding fallbacks, platform
  software/hardware AVIF attempts, and a real chapter URL for
  `Open in WebView` instead of the internal `__map__` URL.

### 1.6.8

- ProChan: decode protected AVIF pieces with Mihon's bundled image decoder
  first, fixing Samsung/Android 14 devices where the platform AVIF decoder
  fails. Platform AVIF/BitmapFactory remain as fallbacks.

### 1.6.7

- ProChan: use the series CDN path (`cdn2`/`cdn3`) when preparing protected
  pages. This fixes `Piece HTTP 404` and only the first 3 pages loading on
  manhua/manhwa titles.

### 1.6.6

- ProChan: mark coin/shortlink-locked chapters as `(مقفل)` and show a clear
  "chapter locked" message instead of a raw HTTP 403. Also fixed chapter
  titles that rendered as `null`.

### 1.6.5

- Added ProChan (`procomic.net` / reader `procomic.pro`), the new home of
  the old ProChan source. The source uses the app API and reconstructs
  protected reader pages from the server's image pieces. It is packaged
  as `...prochan` to avoid colliding with the separate ProComic extension
  in the Keiyoushi repository.

### 1.6.4

- Re-signed all four extensions with the original signing key.
- Includes the MangaArabi full-page reader fix and the MangaArabia extension.

### 1.6.3

- MangaArabi: load the complete reader page list. The site only
  server-renders the first 4 pages, so chapters used to stop at page 4.
- Added MangaArabia (`mangarabia.com`), a separate Arabic manhwa catalog.
- Signed with a temporary key (superseded by 1.6.4).

## Build

Requirements:

- JDK 17
- Android SDK with platform 35 and build-tools 35
- Gradle 8.14.3 (the wrapper is not committed)

```bash
gradle -g /path/to/gradle-home \
  :extensions:unimanga:assembleRelease \
  :extensions:mangarabi:assembleRelease \
  :extensions:mangarabia:assembleRelease \
  :extensions:mangacool:assembleRelease \
  :extensions:prochan:assembleRelease \
  :extensions:azora:assembleRelease \
  :extensions:mangaswat:assembleRelease \
  :extensions:teamx:assembleRelease
```

Create `keystore.properties` in the project root (it is git-ignored):

```properties
storeFile=mihon.keystore
storePassword=...
keyAlias=mihon
keyPassword=...
```

Then package, align, sign, and generate the legacy repository files:

```bash
python scripts/package_repo.py
```

The result is written to `dist/`:

- `index.min.json`
- `repo.json`
- `apk/<package>-v<version>.apk`
- `icon/<package>.png`

## Publish the repository branch

The `repo` branch is an orphan branch containing only the repository files:

```bash
git checkout --orphan repo
cp -r dist/* .
git add apk icon index.min.json repo.json
git commit -m "Update extension repository"
git push origin repo
```

`repo.json` contains the SHA-256 fingerprint of the signing certificate. Keep
`mihon.keystore` and `keystore.properties` safe: every future update must be
signed with the same key, otherwise Mihon will treat the extension as untrusted.

## Notes

- MangaCool hides reader pages behind a short-lived token and a client-side
  proof. The source reads the token from the reader page, computes the proof,
  and calls the same page endpoint the website uses.
- UniManga's detail page renders the first 50 chapters; the rest are loaded
  from `/titles/<slug>/chapter-rows`.
- MangaArabi and MangaCool use their public JSON APIs for lists, search, and
  details.
- Azora uses the Iken JSON API (`api.azorafly.com`). Its post payload can omit
  the chapter list, so the source falls back to `/api/chapters?postId=`.
- MangaSwat uses the site's app API (`appswat.com`) for lists, search,
  details, and reader images.
- Team X scrapes the site and loads its filter options from the `/series`
  page the first time the filter sheet is opened.

## Known issues

- **UniManga:** chapter pages use an interactive Cloudflare challenge. The
  source stops with a clear message instead of waiting; open the chapter once
  in WebView (the **WebView** button on the manga page, or **Open in WebView**
  on the error screen), complete the Cloudflare check, then press **Retry**.
  The clearance cookie is kept for later chapters. Popular, search, and
  details work normally.
- ProChan's API requires Android-app request signatures. The source
  registers a per-process device key automatically and signs its API calls.
  Reader pages are AVIF; they are decoded and composited (Android 12+ for
  AVIF support).
