# Configuration

mihon-source reads a few environment variables at start. Each one can also be given as a file: `NAME_FILE` holds the path of a file with the value (for Docker secrets), used when `NAME` itself isn't set. Everything else (extensions, stores, network profiles, API clients) is managed through the API or the admin UI, and kept as files in the data directory.

| Variable | Default | Meaning |
|---|---|---|
| `MIHON_DATA_DIR` | `/data` | Where all state is kept. `make run` uses `./data` in the repository. |
| `MIHON_TMP_DIR` | *(image: `/tmp`, or `$MIHON_DATA_DIR/tmp` when `/tmp` is noexec)* | The container image's temporary directory (`java.io.tmpdir`). It must allow running code: extensions load a native zstd decoder from it. See [deployment](deployment.md#why-tmp-needs-exec). Outside the image, set `-Djava.io.tmpdir` in `JAVA_OPTS` instead. |
| `JAVA_OPTS` | *(image: heap and collector settings for a small container)* | JVM options. Setting it replaces the image's own, see [Memory](deployment.md#memory). |
| `MIHON_HOST` | `0.0.0.0` | Address to listen on. |
| `MIHON_PORT` | `8902` | Port for everything: gRPC, HTTP/JSON, OpenAPI and the admin UI. |
| `MIHON_ADMIN_TOKEN` | *(generated)* | The admin token. When unset, a token is generated on first start, printed once to standard output and stored only as a hash. Setting it overrides the stored one. |
| `MIHON_SECRET_KEY` | *(generated)* | Base64-encoded 32-byte key used to encrypt secrets at rest (proxy passwords). When unset, one is generated in `secret.key` in the data directory. Keep it with your backups: without it stored proxy passwords can't be decrypted. |
| `MIHON_MAX_EXTENSION_MB` | `50` | Largest extension file accepted, downloaded or uploaded. |
| `MIHON_LOG_FORMAT` | `json` | `json` (one JSON object per line: `time`, `level`, `logger`, `thread`, `msg`, `error`) or `text`. |
| `MIHON_LOG_LEVEL` | `INFO` | `TRACE`, `DEBUG`, `INFO`, `WARN` or `ERROR`. |
| `MIHON_METRICS_PORT` | *(none)* | Also serve `GET /metrics` on this port **without credentials**, e.g. for a scraper on an internal network. Without it, `/metrics` is only on the main port and needs a token with the `metrics` scope. |
| `MIHON_HEALTH_CHECK_INTERVAL` | *(off)* | How often the `source-health` job checks sources, e.g. `6h` or `1d` (plus up to 10% random delay). A round fetches the first page of popular from the selected sources (see the next two settings), two sources at a time in random order with a short random pause before each, through the source's own network profile and rate limits. Off by default; per-source opt-out in the admin UI or with `SetHealthCheck`. The job can always be run by hand. `SetHealthCheckSchedule` overrides this and the next two settings at runtime (see the [API](api.md#checking-sources)). |
| `MIHON_HEALTH_CHECK_LANGS` | *(all)* | Source languages scheduled health checks cover, comma-separated, e.g. `en,fr`. |
| `MIHON_HEALTH_CHECK_SAMPLE` | `10` | How many sources each scheduled round checks: the least recently checked first (ties in random order), so rounds rotate through every eligible source. `all` checks every eligible source each round. Combined with `MIHON_HEALTH_CHECK_LANGS`, the sample comes from those languages. |
| `MIHON_STORE_REFRESH_INTERVAL` | `12h` | How often the `store-refresh` job refreshes every store's index (plus up to 10% random delay), so updates show up. Refreshing never installs anything. `0` or `off` turns the schedule off; the job and single stores can always be refreshed by hand. |
| `MIHON_JOB_HISTORY` | `100` | How many runs of each job are kept. |
| `MIHON_CACHE_TTL_LIST` | `5m` | How long popular, latest and search results are reused. `0` or `off` turns caching off for them. |
| `MIHON_CACHE_TTL_DETAILS` | `10m` | The same for series details and chapter lists. |
| `MIHON_CACHE_TTL_PAGES` | `30m` | The same for a chapter's page list. Images themselves are never cached. |
| `MIHON_CACHE_TTL_FILTERS` | `1h` | The same for a source's filters. |
| `MIHON_CACHE_MAX_MB` | `64` | Memory the result cache may use; the least recently used results go first. `0` turns the cache off. |
| `MIHON_WEBVIEW_URL` | *(off)* | The optional browser service for WebView sources: a headless Chromium's DevTools endpoint, e.g. `http://webview:9222` (the WebSocket address is read from `/json/version`) or a `ws://…/devtools/browser/<id>` URL. Empty means off, and nothing changes. An address or "off" [set over the API or in the admin UI](#setting-the-browsers-address) overrides it. See [the browser service](#the-browser-service-for-webview-sources). |
| `MIHON_WEBVIEW_MAX_PAGES` | `2` | Browser pages open at once, across all sources. A call that finds none free waits up to the load timeout. |
| `MIHON_WEBVIEW_LOAD_TIMEOUT` | `60s` | How long one page load (or script) in the browser may take. |
| `MIHON_WEBVIEW_IDLE_TIMEOUT` | `5m` | Browser contexts nobody used for this long are closed. |
| `MIHON_ADMIN_DIR` | *(bundled)* | Serve the admin UI from this directory instead of the copy in the jar. For development. |

## Network settings: solvers, profiles, assignments

Network settings are managed in the admin UI (Integrations) or with `MihonIntegrationsService`. They form a chain:

1. A **solver** is a FlareSolverr-compatible endpoint (FlareSolverr, Byparr), e.g. `http://flaresolverr:8191`. On its own it does nothing.
2. A **network profile** uses at most one solver, plus an optional proxy, user agent, headers, rate limit, concurrency limit, timeouts and cookie jar.
3. A profile applies to the sources **assigned** to it, or, as the **default profile**, to every source without an assignment.

A profile's connect, read and call timeouts replace those of the source's client, which default to 30 seconds to connect, 30 seconds per read and 2 minutes for a whole request; the read timeout applies to writes too. A profile's call timeout also replaces a longer one an extension sets, so a short value can break extensions that need more time. The call timeout covers the whole request, a challenge solve and the reading of the body included; so does a wait for the rate or concurrency limit, but not one for [memory to work on a page](deployment.md#memory). A call that times out or is cancelled while it waits for a limit stops waiting and uses up none of it. mihon-source also limits a whole source operation to 2 minutes.

Each source uses, in order: a profile pushed by a host (`SetNetworkProfile`), its assigned profile, the default profile, or a direct connection with no solver.

The common setup, a solver for every source, is one step: add the solver while no profiles exist and a profile `default` that uses it is created and made the default. Later, the Integrations page flags solvers that no profile uses, with a button to put one on the default profile.

A request counts as an anti-bot challenge when the site answers 403 or 503 with `cf-mitigated: challenge`, with a Cloudflare `Server` header, or with a challenge page in the body. A JSON body without `cf-mitigated: challenge` doesn't count: it is the site's own refusal, which the source gets as it is. A body that starts with `<` is a page, whatever it is labelled as. A challenge is sent to the source's solver. The request is then sent to the site again with the clearance cookies and the user agent the solver reported. If that gets it past the challenge, later requests use them too, also after a restart, unless the profile pins a fixed user agent. The user agent is kept with the clearance cookies and goes when they are cleared, imported over or expire. If the challenge isn't passed, the source goes back to the cookies and user agent it had, also when rounds for several hosts of a domain, or of sources that share a cookie jar, overlap. A challenge with no solver configured fails with the `CLOUDFLARE_CHALLENGE` error reason. Other 403 and 503 responses aren't sent to the solver. They are [logged](#when-a-source-refuses-requests), noting that they weren't recognized and whether a solver's user agent was in use (a request made outside a source call is logged on its own).

If the site still challenges a request after it was solved and the solver has **response fallback** on, the solver's own copy of the page is used instead. This is for `GET` requests only, the one method a solver sends: any other request fails with `CLOUDFLARE_CHALLENGE`. So does one whose copy isn't its answer: an object that only reports an error, another challenge page, a web page where the request accepts JSON only (not `*/*`), or any copy when the request has an `Authorization` header, as the solver sends none of the request's headers. A copy only answers the URL it was fetched for, so requests for several URLs of one host are solved one after another, each with its own solver call; when many wait on a slow solver, the later ones can run into the request timeout. Requests share a solve only when they also go through the same proxy (a clearance is bound to the address it was solved from). A request that times out or is cancelled stops waiting at once, and a solve still in line that no request waits for any more is skipped, so retries aren't held up behind it.

A solver returns what its browser shows, so a JSON or plain text answer comes wrapped in the browser's viewer page. The body is taken back out of it, with the status the solver reported; any other page is passed on as it is, with status 200. Solvers often report 200 even when the site answered with an error, so keeping the status helps only partly.

When the solver reports that it found no challenge ("Challenge not detected") and the refusal the request got after the round is an error object, or no copy is used for the request (response fallback off, not a `GET`, or an `Authorization` header) and it stays challenged, the solver isn't asked again for that part of the site for 10 minutes. The same goes for an error object as the solver's copy that refuses the caller (401, 403, 429 or 503, as the status the solver reports, or as a `status`, `statusCode`, `status_code` or `code` in the object itself or in its `error` or `errors`, as a number or as text). Any other error object as the copy can be about one page, such as a title the site removed: it pauses that URL, and three different URLs pause their part. Once a part has been paused, one more such error pauses it again, until a copy works there or a round passes. Where copies have worked, an error object pauses no URL. Other rounds that get the request no answer (a web page instead of JSON, another challenge page, no page at all, or any other refusal) can be one page's own, so it takes three in a row: of the same URL to pause that URL, or of different URLs to pause their part. What is counted are solver rounds: requests that share one count once. A request waiting in line for a round looks at the pause again when its turn comes, so a burst of requests at a site that refuses stops after a few rounds. A copy that works, or a round that passes, starts the count again. Requests are still sent to the site directly; those of that part it challenges meanwhile fail with `CLOUDFLARE_CHALLENGE`. A part is the first segment of the URL's path (`/api`, `/title`), together with the next one when the first is a language code (`/en/api`, `/pt-br/title`); requests no copy could answer (not a `GET`, or with an `Authorization` header) are one part of their own for the whole site. So an API call that fails doesn't keep pages elsewhere on the site from their copies, but it can hold up pages that share its part until one of their copies has worked. Parts whose pages the solver's copies have answered since the service started are an exception: requests a copy could answer still go to the solver. A clearance that passes ends the site's pauses. Otherwise a pause only ends by itself or with a restart. Solvers that don't say whether they found a challenge are asked every time.

## When a source refuses requests

Look in the service's log. When a source call fails after a site answered with an error status (4xx or 5xx), a `WARN` line says what the answer was:

```text
Source 1234 pages: GET site.example/api/chapter/*/pages answered HTTP 429 (Server: nginx; Content-Type: text/html; Retry-After: 120)
```

It has the source's ID, the operation (`pages`, `check_pages`, `search`, …), the request's method, host and path, the status, and the `Server`, `Content-Type`, `Retry-After` and `cf-mitigated` response headers where the answer had them. It never has a query string, user info, cookies, request headers or a body. Path segments that look like tokens are shown as `*`, and a long path is cut. Segments under 16 characters are shown as they are, short tokens too, unless they hold something like a query or an address. An error the extension got over, for example by trying again, is no warning and isn't logged, with one exception: a 403 or 503 that may have been an unrecognized challenge (or a challenge there was no solver for) is written in the same form at `INFO` when the call ends, whether the call succeeded or failed on something else. Such a source often just looks empty.

The service doesn't see the answer when the extension uses a client of its own, sets its own event listener on the source's client, or makes the request on a thread of its own. A call that then fails on the refusal still gets a `WARN` line, with the source, the operation and the status:

```text
Source 1234 pages: failed with HTTP 429, but the answer itself wasn't seen
```

A busy source doesn't fill the log: the same source, operation, host and status is logged at most once in 5 minutes, and the next line says how many more there were.

For a 429, callers get the site's `Retry-After` (in seconds or as a date, at most 1 hour) as the time to wait, or 30 seconds when the site named none.

## The browser service for WebView sources

Some extensions need a WebView. mihon-source has no browser of its own; it can use an optional headless Chromium running as its own container, spoken to over the Chrome DevTools Protocol (CDP). Its address comes from `MIHON_WEBVIEW_URL` or is [set while the service runs](#setting-the-browsers-address). Without either nothing changes: WebView sources fail as before (a call answers `UNSUPPORTED`, saying a WebView needs the browser), and checks, health and the [compatibility checker](compat-check.md) report them as `NEEDS_WEBVIEW`, with a hint on enabling the browser.

With a browser configured:

- Sources that drive a WebView become callable: each `android.webkit.WebView` an extension creates is a page in the browser (see [extensions](extensions.md#webview)). Checks and health report their real outcome.
- mihon-source connects on first use and reconnects on the next call after the browser went away, so restarting the browser needs no restart of mihon-source.
- `Health` treats the browser as an optional check: when it can't be reached the service reports `DEGRADED` with a message, never `NOT_SERVING`, and other sources keep working.
- Metrics: `mihon_webview_up` (reachable when last tried), `mihon_webview_pages_open`, `mihon_webview_loads_total{outcome}` (`ok`, `timeout`, `error`) and `mihon_webview_failures_total{kind}` (`connect`, `disconnect`, `timeout`, `load`, `protocol`, `busy`). They appear only when the browser is configured.

- Each source gets its own browser context with its profile's proxy, user agent and cookie jar; `CookieManager` uses the source's jar while a browser is configured (see [extensions](extensions.md#webview)).
- A WebView source called while the browser is unreachable fails with `WEBVIEW_UNAVAILABLE` (ErrorInfo metadata on a `SOURCE_DOWN` error), and its health says so.
- The admin UI's Integrations page shows the browser (configured, up or down, pages and contexts open) with a Test button; the API is `GET /v1/admin/browser` and `POST /v1/admin/browser/test`.

### Setting the browser's address

The browser can be turned on, moved and turned off without a restart, on the Integrations page or with `SetBrowser` (`PUT /v1/admin/browser`, admin scope):

| Body | Effect |
|---|---|
| `{"setting": {"url": "http://webview:9222"}}` | Uses this address |
| `{"setting": {"url": ""}}` | No browser, whatever `MIHON_WEBVIEW_URL` says |
| `{}` | Forgets the stored setting: `MIHON_WEBVIEW_URL` applies again |

A stored address or "off" overrides `MIHON_WEBVIEW_URL` and survives restarts. It takes effect at once: calls that are using the previous browser end with an error that says to try again, and later ones use the new one. The address isn't connected to before it's saved, so try it first: **Test address**, or `POST /v1/admin/browser/test` with `{"url": "…"}`, which opens a page in it without using it for anything else.

The address is never followed to another place. When it answers with a redirect (to `https://`, say), the test and the browser's status say so, whether the address was stored, is being tried or comes from `MIHON_WEBVIEW_URL`: set the address it redirects to instead (as `ws(s)://` if it has a path, which isn't used over `http(s)://`).

Over the API, an address must be an `http(s)://` or `ws(s)://` URL without credentials (`user:password@`), query or fragment. A browser that needs a token in the query has to be a `ws(s)://` address in `MIHON_WEBVIEW_URL`, with nothing stored (over `http(s)://` the query isn't sent). A `PUT` with a field that isn't listed above is refused. `GetBrowser` shows the address in use without credentials, query or fragment, and says in `addressSource` whether it's stored, from the environment or there's none; of the environment's address it leaves out the path too (`/…`), which may hold a token. A stored value that can't be used (the file was changed by hand, say) is ignored with a warning, and the environment's applies. The `MIHON_WEBVIEW_MAX_PAGES` and timeout settings apply to every address.

**Keep the DevTools port internal.** CDP has no authentication: anyone who reaches the port controls the browser and everything open in it: every source's cookies and logins in their contexts, pages through every source's proxy, and files the browser can read. Never publish it (no `ports:` in compose); put the browser on a network only mihon-source can reach, run it as non-root with a memory limit. If Chromium's sandbox is off in the container, the container is the boundary.

Messages from the browser aren't limited in size (very large pages can need a few hundred MiB for a moment), so only use a browser service you run yourself.

**What the proxy covers.** A source's pages load through its profile's proxy, and a page whose source can't be told isn't loaded at all. Chromium's WebRTC is the exception: a page's script can use it to send UDP past the proxy and learn the browser's own address. If that matters, start Chromium with `--force-webrtc-ip-handling-policy=disable_non_proxied_udp`, or give its container no route out other than the proxy.

Chromium refuses DevTools requests whose `Host` header is a name rather than an IP address or `localhost`. Over plain `http://` or `ws://` to a named host (a compose service name, say), mihon-source therefore sends `Host: localhost`. Over `https://` or `wss://` the real name is kept, for a proxy in front.

## Data directory

| Path | Contents |
|---|---|
| `auth/admin-token.json` | Hash of the generated admin token |
| `auth/clients.json` | API clients: names, scopes and key hashes |
| `secret.key` | The generated encryption key (unless `MIHON_SECRET_KEY` is set) |
| `extensions/<package>/` | Each installed extension: `extension.jar` (APKs are converted at install) and `extension.json` |
| `prefs/<source id>.json` | Each source's settings (the extension's SharedPreferences) |
| `prefs/named/` | Other SharedPreferences extensions create |
| `cookies/<source id>.json` | Each source's cookie jar, with the user agent that a solver's clearance cookies are bound to. Shared jars are `cookies/shared-<name>.json` |
| `cache/` | The cache directory extensions see |
| `config/integrations.json` | Solvers, network profiles, assignments and the default profile. Proxy passwords are encrypted |
| `config/pushed-profiles.json` | Network profiles pushed by a host (SetNetworkProfile) |
| `stores/stores.json` | Added extension stores and their pinned signing keys |
| `stores/<store id>.json` | The last good copy of each store's extension list |
| `config/source-health.json` | Each source's last health check, and the sources scheduled checks skip |
| `config/browser.json` | The browser address (or "off") set with `SetBrowser`, which overrides `MIHON_WEBVIEW_URL`; absent until set |
| `config/health-check-schedule.json` | The health-check schedule set with `SetHealthCheckSchedule`, which overrides the `MIHON_HEALTH_CHECK_*` variables; absent until set |
| `jobs/<job id>.json` | Each job's recent runs, newest first |

Files that hold hashes, keys, cookies or encrypted secrets are created readable by their owner only.

Every file is saved by writing a temporary file, flushing it to disk, and renaming it over the old one, so a crash or a power cut leaves either the old version or the new one. A file that can't be read anyway (damaged by something outside the service) doesn't stop the service: it's renamed to `<name>.corrupt-<time>`, an error is logged, and the service carries on as if the file were missing. What that means depends on the file: a damaged `auth/clients.json` loses the API clients (create new keys with the admin token), a damaged `auth/admin-token.json` prints a new admin token, and a damaged store or settings file starts empty. The renamed file is kept for inspection; delete it once you no longer need it.

## Lost the admin token?

Stop the service, delete `auth/admin-token.json` and start it again: a new token is printed. Or set `MIHON_ADMIN_TOKEN`.
