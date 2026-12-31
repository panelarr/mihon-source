# Extensions and stores

mihon-source runs Mihon extensions. It ships with **none** and with **no store configured**: you choose what to install.

## Installing

- **From a URL or an upload** (`InstallExtension`, or `POST /v1/admin/extensions/upload`): a `.jar` or an `.apk`. You can pass the expected SHA-256 of the file and the expected signing fingerprint; a mismatch aborts the install.
- **From a store** (`MihonStoresService`): store indexes are refreshed every 12 hours by default (`MIHON_STORE_REFRESH_INTERVAL`), so available updates are listed, but updates are only installed when you ask. Add the store's `repo.json` URL (or an index URL), browse what it offers, install and update. When a store is added, the signing key it announces is **pinned**: every file installed from it must be signed with that key, and a later refresh that sees a different key fails instead of changing the pin. To trust a new key, remove the store and add it again.

Supported: extensions built against extensions-lib **1.4 to 1.6**. Others are refused with an error that says why.

Icons: an extension's launcher icon is taken from its file when it uses the usual resource name, otherwise from the store it was installed from. They're served by the service (see [the API](api.md)).

What's reported for each installed extension: version, lib version, sources, the SHA-256 of the file, the signing certificate fingerprint (empty when unsigned), and load errors.

## Languages

Many extensions provide one source per language. An extension's **languages** setting (the Languages control on its card in the admin, or `SetExtensionLanguages`, `PUT /v1/admin/extensions/{pkgName}/languages`) decides which of them exist: sources in other languages aren't listed, health checks skip them, and calls to them answer NOT_FOUND. None set means all. The setting survives updates. `"all"` and `"multi"` are languages like any other: tick them to keep multi-language sources.

Installing the version that's already installed (and working) is a no-op, so retrying an install is safe. An install that's cancelled while downloading leaves the previous version in place; once the download is done, it runs to the end.

## Store formats

`repo.json` with an `index_v2` pointer to a protobuf index (`index.pb`, possibly gzipped) or a JSON index, including the optional `jarUrl` field some stores add (jars skip the APK conversion). A legacy `index.min.json` works as a fallback; it has no signing key.

## Settings and data

A source's settings come from its preference screen and are stored like on Android, per source, under `prefs/`. Its cookies are kept under `cookies/`; admins can list, import and clear them over the [API](api.md#cookies). Uninstalling keeps both unless you ask to delete the data. Some extensions read settings once when they're created; reload the extension if a change doesn't take effect.

## Android behaviour

Extensions are written for Android, and some Android behaviour differs from the JVM's. Where it matters, the host follows Android:

- **Configuration:** `Resources.getConfiguration()` describes a phone held upright in day mode, with the screen size of the display metrics, in the language of the service's Java process (`LocaleList.getDefault()`). Each call returns its own copy, so changing it affects nothing else. Android resources don't exist here: strings, arrays, colors and dimensions come back empty or zero. `Drawable` and `ColorDrawable` are there so that code referring to them loads; nothing is drawn.
- **Missing APIs:** a class or method the stand-ins lack fails the call with [`UNSUPPORTED` and its name](api.md#what-the-service-doesnt-have). Please report it.
- **Dates:** Android's `SimpleDateFormat` is ICU's, which accepts more pattern letters, reads `ZZZZZ` as an ISO offset (`+02:00`) and `SSSSSS` as a fraction of a second. When an extension is loaded, its `new SimpleDateFormat(…)` calls are rewritten to create an ICU-backed subclass, so dates parse as they do on a phone. Nothing else in the extension changes.

## WebView

mihon-source has no browser engine of its own. Extensions that subclass `WebViewClient` are flagged when they load. Without the [optional browser service](configuration.md#the-browser-service-for-webview-sources) their sources report the `needs_webview` capability, creating a WebView throws, so most of their calls fail, and checks report `NEEDS_WEBVIEW` with a hint. With it, the capability isn't reported and every WebView an extension creates drives a page in the browser over CDP:

| Android | In the browser |
|---|---|
| `loadUrl` (with extra headers), `loadData`, `reload`, `stopLoading` | `Page.navigate`; extra headers are added to the main request only |
| `loadDataWithBaseURL` | The base URL is loaded and its document is answered with the data, so the page gets the base URL's origin (a data URL when the base isn't http(s)) |
| `evaluateJavascript` | `Runtime.evaluate`; the callback gets JSON, as on Android: strings quoted, `undefined`, functions and failures as `null`. Promises aren't awaited |
| `addJavascriptInterface` | A CDP binding plus an injected object with the `@JavascriptInterface` methods, from the next page load on |
| `getSettings`: user agent, JavaScript enabled | `Emulation.setUserAgentOverride`, `Emulation.setScriptExecutionDisabled`. JavaScript is off by default, as on Android |
| `onPageStarted`, `onPageFinished` | The main frame's navigation and load events |
| `shouldInterceptRequest`, `shouldOverrideUrlLoading` | Requests are paused (`Fetch.requestPaused`) and answered with `fulfillRequest`, `continueRequest` or, for an overridden navigation, `failRequest`. Only clients that override these pay for it |
| `onReceivedError` | A main-frame load that failed or timed out, followed by `onPageFinished` for the failed URL. Chromium's own error page fires no callbacks, and `getUrl`/`getTitle` give the failed URL |
| `CookieManager` | The source's cookie jar, which the page's cookies are kept in step with (see **Cookies** below) |
| `destroy` | The page closes; the source's browser context closes when idle |

**Threading.** Extensions use a WebView as on Android: they create and call it on the main looper (`Handler(Looper.getMainLooper())` or `Dispatchers.Main`) and wait on their own thread for a callback. A source call runs on one of the service's I/O threads, never an RPC thread, so that wait blocks only the call. Every WebView method just queues a command and returns, whatever thread calls it, so the main looper never waits for the browser. Each WebView runs its commands in order on its own coroutine. Those coroutines, and the CDP traffic, run on threads of their own, never on the I/O threads that waiting source calls hold, so many blocked calls can't starve the callbacks they wait for. Page callbacks, URL-loading decisions and script results are posted to the main looper. `shouldInterceptRequest` and JavaScript interface methods run on a separate pool of background threads, as on Android. Anything extension code throws in a callback is logged and handled as Android would: a throwing `shouldInterceptRequest` lets the request through, and a broken response stream fails only that request. The WebView keeps working.

**Per-source contexts.** A WebView made during a source's call (or inside its HTTP client's interceptors, also on OkHttp's own threads) belongs to that source. All of a source's WebViews share one browser context, created with its network profile's proxy (an HTTP proxy's username and password answer the proxy's challenge; Chromium can't use a SOCKS proxy with a password, so such a load fails with that reason). Everything goes through that proxy, loopback addresses included. When the source's proxy or cookie jar changes, an open WebView's next load gets a new page with the new settings. A WebView whose extension leaves the user agent alone uses the source's user agent, the one its HTTP client sends. Loads of one host in one source take turns, as solves do, so a second load finds what the first earned.

**Which source a WebView belongs to.** The source follows the call through `Handler`, `Dispatchers.Main` and the WebView's callbacks. On a thread the service doesn't know (a dispatcher the extension switched to with `runBlocking`, an Rx scheduler, a plain `Thread`) the calling code's extension tells: if it has one source, that's the one. If it has several, or the WebView is made while the extension is still loading, nobody can tell. Then the service refuses rather than guess, since the page might miss the source's proxy or get another source's cookies: every load fails with `onReceivedError` and that reason, `CookieManager` finds no cookies and stores none, and the log names the extension once. A source call that fails after such a refusal reports `UNSUPPORTED` with that reason, and so does the source's health; it's noted for each source of the extension. The same goes for a WebView refused for lack of a browser. A refusal never replaces an answer the site gave, a network failure, a not-found or invalid-argument answer, or the call's own timeout: those keep their reason, so a slow site is still retried. Extensions with several sources avoid this by creating the WebView on the main looper from the call's own thread, as most do.

**Cookies.** `CookieManager` and the source's WebViews use the source's own cookie jar, the one its HTTP client uses, so one source's cookies never reach another. Before a load the browser context is made to match the jar: cookies the jar got or renewed go in, and cookies removed from it are deleted from the context. After loads and scripts, only what the browser changed since the last sync goes to the jar (new, changed and deleted cookies), so a cookie the HTTP client renewed meanwhile isn't replaced by the browser's older copy. Some limits remain:

- A cookie removed through `CookieManager` leaves the browser with the source's next load; until then a page that's open may still send it.
- If both the browser and the HTTP client change the same cookie between two syncs, the browser's value wins.
- `SameSite` is kept. The jar has no notion of partitioned cookies: once their context has closed, they come back unpartitioned.

**Limits.** At most `MIHON_WEBVIEW_MAX_PAGES` pages are open at once across all sources; a WebView that finds none free waits up to the load timeout, then reports an error. A load waiting for its host's turn holds no page (an open WebView gives its page back meanwhile), so one source's slow host can't keep pages from other sources; there's no limit per source beyond that, so loads of different hosts can still fill them all. A load longer than `MIHON_WEBVIEW_LOAD_TIMEOUT` is stopped and reported as `ERROR_TIMEOUT`; the WebView keeps working. A source's context closes after `MIHON_WEBVIEW_IDLE_TIMEOUT` unused (its cookies are in the jar by then). When the browser is configured but unreachable, the source's call fails with `SOURCE_DOWN` and ErrorInfo metadata `detail=WEBVIEW_UNAVAILABLE`, and checks and health report `WEBVIEW_UNAVAILABLE`; other sources aren't affected, and the next call after the browser is back works.

A WebView the extension leaves idle for the load timeout (`MIHON_WEBVIEW_LOAD_TIMEOUT`) gives its page back, so a forgotten WebView can't hold one of the `MIHON_WEBVIEW_MAX_PAGES` pages; using it again opens a fresh, blank page (`getUrl` and `getTitle` are null until the next load).

Not supported yet: JavaScript interface methods can't return values to the page (CDP bindings are one-way), so sources that need that don't work. `WebChromeClient` and `onReceivedHttpError` are never called, and subresource failures aren't reported. A challenge built to need a person may still fail headless.

## Limits

- **JavaScript:** QuickJS and Duktape are emulated on GraalJS, started on first use. Scripts get no host access and a 30-second limit per evaluation.
- **Images:** WebP is decoded but not encoded. Extensions that re-encode images as WebP get JPEG or PNG instead. How much memory pictures may take at once is [limited](deployment.md#memory).
- **Untrusted code:** extensions run inside the service's JVM. Their classloader hides the service's own classes, but it's not a sandbox. Install only extensions you trust, verify fingerprints, and run the service in its own hardened container ([deployment](deployment.md)).
