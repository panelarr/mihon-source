# API

mihon-source serves two APIs, both defined as protobuf:

- **`panelarr.source.v1`** (`SourcePluginService`): the source API, from [source-api](https://github.com/panelarr/source-api) (pinned in [`third_party/source-api/`](../third_party/source-api)). List sources, browse (popular, latest, search with filters), series details, chapters, pages, images and source settings. Any Panelarr source plugin implements the same contract. mihon-source has no plugin-level configuration (`GetConfig`/`SetConfig` answer UNIMPLEMENTED): it is configured through its own admin API and environment. Every source carries its Mihon source ID as `compat_ids: ["mihon:<id>"]`, the number Mihon backups use for it, so a host can match imported data to the source; the admin API's extension and store listings (`ExtensionSource`, `AvailableSource`) carry the same value.
- **`panelarr.mihon.v1`** (in [`proto/`](../proto)): the admin API. Extensions (`MihonAdminService`), extension stores (`MihonStoresService`), API clients (`MihonClientsService`) and network settings (`MihonIntegrationsService`).

Both are served on one port in three ways:

| Protocol | How to call it |
|---|---|
| gRPC (and gRPC-Web) | Any gRPC client. This is the primary interface between services. Server reflection is on (admin scope), e.g. `grpcurl -H 'authorization: Bearer <admin token>' -plaintext localhost:8902 list` |
| HTTP/JSON | The REST-style routes from the `google.api.http` annotations, e.g. `GET /v1/sources`. JSON field names **and query parameters** are lowerCamelCase (`?seriesKey=...`), 64-bit integers are strings, enums are their names, durations are strings like `"30s"`. |
| OpenAPI | The document is at `/openapi.yaml` and Swagger UI at `/docs/`. It is generated from the protos (`make gen`). |

Two HTTP routes have no RPC of their own:

| Route | Does |
|---|---|
| `GET /v1/sources/{sourceId}/image?ref=<ref>` | Streams an image through the source's client: a `Page.ref` from ListPages, or an absolute image URL such as a cover. The HTTP form of `FetchImage`. Scope `sources:read`. |
| `GET /v1/sources/{sourceId}/icon` | The icon of a source's extension. `Source.iconUrl` points here when there is one. Scope `sources:read`. |
| `GET /v1/admin/extensions/{pkgName}/icon` | An installed extension's icon. Scope `admin`. |
| `GET /v1/admin/stores/{storeId}/extensions/{pkgName}/icon` | A store's icon for an extension it offers, fetched through the service and cached for a week, so clients never load images from the store. Scope `admin`. |
| `POST /v1/admin/extensions/upload` | Installs an extension from `multipart/form-data`: field `file`, optional `expectedSha256` and `expectedSigningFingerprint`. Answers like `InstallExtension`. Scope `admin`. |

## Health and metrics

| Route | Does |
|---|---|
| `GET /healthz` | Liveness: 200 while the process serves requests. No credentials. |
| `GET /readyz` | Readiness: 200 once installed extensions are loaded and the server is up, 503 before. No credentials. |
| `GET /v1/health` | The source API's Health: `DEGRADED` when some extensions failed to load. No credentials. |
| `GET /metrics` | Prometheus metrics. Needs the `metrics` scope (or `admin`), or use the separate `MIHON_METRICS_PORT`. |

Metrics include the JVM's, `mihon_source_call_seconds` (count, sum and max per `source`, `operation` and `outcome`, where the outcome is `ok`, an error reason such as `SOURCE_DOWN`, or a gRPC code name), `mihon_solver_solves_total` (per `solver` and `outcome`), `mihon_webview_refusals_total` (per `cause`: `no_browser` or `source_unknown`, one per refused WebView), `mihon_extensions` (per `status`), `mihon_sources`, `mihon_source_health` (per `source`), `mihon_cache_lookups_total` (per `operation` and `result`: `hit`, `miss`, `shared` or `bypass`), and for [jobs](#jobs) `mihon_job_runs_total` (per `job`, `status` and `trigger`), `mihon_job_duration_seconds` (per `job`) and `mihon_job_running` (per `job`, 1 while it runs). Labels never contain URLs, queries or credentials.

A Prometheus scrape config with a key:

```yaml
scrape_configs:
  - job_name: mihon-source
    authorization:
      credentials: msk_...   # a client key with the metrics scope
    static_configs:
      - targets: ["mihon-source:8902"]
```

## Authentication

Every call except `GET /v1/health` (gRPC `Health`), `/healthz` and `/readyz` needs a bearer token:

```sh
curl -H "Authorization: Bearer $TOKEN" localhost:8902/v1/sources
```

Over gRPC, send the same value in the `authorization` metadata.

There are two kinds of token:

- **The admin token** can do everything. The admin UI logs in with it. See [configuration](configuration.md).
- **Client API keys** belong to clients (a Panelarr server, a script) and carry scopes:

| Scope | Allows |
|---|---|
| `sources:read` | Every read of the source API |
| `sources:write` | `sources:read`, plus changing source settings and pushing network profiles |
| `metrics` | Reading `/metrics`, nothing else |
| `admin` | Everything, including the admin API |

Any valid token may call `GET /v1/whoami` to see who it is and which scopes it holds.

Create a client with the admin token. The key is in the response and is **never shown again**: only a hash is stored. Rotate it to get a new one.

```sh
curl -H "Authorization: Bearer $ADMIN" -X POST localhost:8902/v1/admin/clients \
  -d '{"name": "my-script", "scopes": ["sources:read"]}'
# {"client": {"id": "…", "keyPrefix": "msk_…", …}, "apiKey": "msk_…"}

curl -H "Authorization: Bearer $ADMIN" -X POST localhost:8902/v1/admin/clients/<id>/rotate
curl -H "Authorization: Bearer $ADMIN" -X DELETE localhost:8902/v1/admin/clients/<id>
```

Request bodies are JSON. A body sent without a JSON content type (as `curl -d` does) is read as JSON anyway.

## Browsing a source

```sh
curl -H "Authorization: Bearer $KEY" localhost:8902/v1/sources
curl -H "Authorization: Bearer $KEY" "localhost:8902/v1/sources/$SOURCE/popular?page=1"
curl -H "Authorization: Bearer $KEY" "localhost:8902/v1/sources/$SOURCE/filters"
curl -H "Authorization: Bearer $KEY" -X POST "localhost:8902/v1/sources/$SOURCE/search" \
  -d '{"query": "abc", "page": 1, "filters": [{"path": [4, 0], "triState": "TRI_STATE_INCLUDE"}]}'
curl -H "Authorization: Bearer $KEY" "localhost:8902/v1/sources/$SOURCE/series?key=$SERIES"
curl -H "Authorization: Bearer $KEY" "localhost:8902/v1/sources/$SOURCE/chapters?seriesKey=$SERIES"
curl -H "Authorization: Bearer $KEY" "localhost:8902/v1/sources/$SOURCE/pages?chapterKey=$CHAPTER"
```

- **Languages:** an extension's enabled languages (`SetExtensionLanguages`) decide which of its sources are listed; the others answer NOT_FOUND. `Extension.enabled_langs` and `ExtensionSource.available` show the setting. See [extensions](extensions.md#languages).
- **Pasted URLs:** `ResolveUrl` (`POST /v1/resolve-url`) turns a web URL into a series. mihon-source tries each candidate source (the one asked for, or every source with its own resolver or on the URL's site) in this order:
  1. the source's own resolver, if it has one; a resolver that fails doesn't stop the others;
  2. the URL's path (and query) relative to the source's base URL as the series key, as most Mihon sources key series by path: it counts when the source turns that key back into the same web URL and the series' details load with a title;
  3. a search for the URL (many sources accept that), taking the result whose web URL matches.

  These answers are verified. Only when no source gives one does mihon-source fall back to a search that returned a single result whose web URL is different: that answer may be an unrelated series, so it sets `bestEffort`.
- **Keys** (series keys, chapter keys, page refs) are opaque: store them and pass them back unchanged.
- **Filters** have no stable names, so a `FilterValue` addresses a filter by its position in `GetFilters`: `[index]`, or `[group index, child index]` inside a group. Filters you don't send keep their defaults.
- **Network profile in use:** `GetNetworkProfile` (`GET /v1/sources/{sourceId}/network-profile`) says which profile a source uses: one a host pushed (`PUSHED`), one assigned in this service or its default (`PLUGIN`), or none (`NONE`). Proxy passwords never come back. A pushed profile wins and is kept across restarts; pushing an empty profile removes it.
- **Restarts:** `Health` carries `instance_id`, new on every start, so a host knows to push its profiles and settings again.
- **Settings** come as a JSON Schema (`GET .../settings/schema`). The display order is in `x-order`. Choices use `enum` with labels in `x-enumNames`. Change values with `PATCH .../settings`; only the keys you send change, and a source may refuse a value. Text settings the extension shows as a password (tokens, passwords) are marked `writeOnly`: they come back empty, and sending them back empty keeps the stored value.
- **Caching:** results are kept for a short time, so repeating a call doesn't hit the site again: lists (popular, latest, search) for 5 minutes, series and chapters for 10, pages for 30, filters for an hour. Identical calls made at the same time share one site request. Errors and images are never cached. Send `Cache-Control: no-cache` (an HTTP header or gRPC metadata) to fetch fresh, or set `refresh` on `GetSeries` and `ListChapters` (`?refresh=true` over HTTP), e.g. to check for new chapters now; the fresh result replaces the cached one. Changing a source's settings or network profile, or reinstalling, updating or removing its extension, drops its cached results. Lifetimes and the size limit are in [configuration](configuration.md).

## Checking sources

`CheckSources` (`POST /v1/admin/checks`, admin scope) runs checks now, on chosen sources or all of them. Steps: `POPULAR` (the default), `LATEST`, `SEARCH` (with `searchQuery`, or the first popular title), `DETAILS`, `CHAPTERS`, `PAGES`, `IMAGE`. Each step feeds the next (a series from the list, its last chapter, that chapter's first page), and steps a requested one needs are added. Each step reports `ok`, `skipped`, the error `reason`, a `detail` such as "20 series", and its duration. A step whose time ran out behind another call for the same title is `skipped`, not failed.

```sh
curl -H "Authorization: Bearer $ADMIN" -X POST localhost:8902/v1/admin/checks \
  -d '{"sourceIds": ["123"], "steps": ["CHECK_STEP_IMAGE"]}'
```

The result becomes the source's health: `Source.health` in `ListSources`/`GetSource` has the status (`OK` or `FAILING` with a reason such as `SOURCE_DOWN`, `CLOUDFLARE_CHALLENGE` or `NEEDS_WEBVIEW`), the latency, when it was checked, and whether scheduled checks are off for it. The `source-health` [job](#jobs) records the same, on its schedule (see `MIHON_HEALTH_CHECK_INTERVAL` in [configuration](configuration.md)) or when run by hand. `SetHealthCheck` (`PUT /v1/admin/sources/{sourceId}/health-check`) turns them off or on per source.

The schedule (interval, languages, sample) comes from the `MIHON_HEALTH_CHECK_*` environment variables until it's set over the API: `GetHealthCheckSchedule` and `SetHealthCheckSchedule` (`GET`/`PUT /v1/admin/health-checks/schedule`, body `{"schedule": {"interval": "21600s", "langs": ["en"], "sample": 10}}`). No interval turns scheduled checks off; at least a minute otherwise. The job's next run follows the new interval at once, the schedule's languages and sample become its params' defaults, and the setting survives restarts. Sending no `schedule` goes back to the environment's. The `source` field says where the schedule in effect comes from.

A `source-health` run for given `source_ids` notes every step's result (what it found, or why it failed or was skipped), so asking for a check of one source shows the same detail as `CheckSources`. The metric `mihon_source_health{source}` is 1 for OK and 0 for failing.

## The browser service

`MihonIntegrationsService` (admin scope) shows, sets and tries the optional [browser service](configuration.md#the-browser-service-for-webview-sources) WebView sources use.

| Call | HTTP |
|---|---|
| `GetBrowser` | `GET /v1/admin/browser`: whether one is configured and answers, its address and where that comes from, and how much is in use |
| `SetBrowser` | `PUT /v1/admin/browser` with `setting.url` (empty for none), or without `setting` to go back to `MIHON_WEBVIEW_URL`. See [setting the browser's address](configuration.md#setting-the-browsers-address) |
| `TestBrowser` | `POST /v1/admin/browser/test`: the browser in use, or with `url` another address, which is only tried |

## Cookies

`MihonIntegrationsService` (admin scope) lists, imports and clears the cookies of a source's jar, the one its HTTP client and WebViews use, with or without a browser. Cookie values are never returned, also not in errors.

| Call | HTTP |
|---|---|
| `ListSourceCookies` | `GET /v1/admin/sources/{sourceId}/cookies`: name, domain, path, expiry and flags |
| `ImportSourceCookies` | `POST /v1/admin/sources/{sourceId}/cookies/import` with `format`, `text` and, for a header, an optional `url` |
| `ClearSourceCookies` | `DELETE /v1/admin/sources/{sourceId}/cookies`, or `?domain=<domain>` for one domain and its subdomains. It can't be undone. |

```sh
curl -H "Authorization: Bearer $ADMIN" -X POST localhost:8902/v1/admin/sources/$SOURCE/cookies/import \
  -d '{"format": "COOKIE_FORMAT_HEADER", "text": "session=...; theme=dark"}'
```

- **Formats:** `COOKIE_FORMAT_NETSCAPE` (a `cookies.txt`), `COOKIE_FORMAT_JSON` (a browser extension's export) and `COOKIE_FORMAT_HEADER` (`name=value; …`, for `url`, by default the source's home page; such cookies are host-only session cookies). At most 1 MiB and 3000 cookies.
- **Only the source's own sites:** a cookie is taken when its domain is a host of the source (its home page or base URL) or shares that host's registrable domain. Others are skipped, so a whole browser's export can be pasted safely. A source that signs in on an unrelated domain can't get that domain's cookies this way.
- **The answer** counts what was imported and what was skipped, by reason (invalid, expired, other site), and names skipped entries by position and cookie name.
- **Import merges:** it replaces cookies with the same name, domain and path and keeps the rest. When the text itself has several such cookies, the last one wins; the others count neither as imported nor as skipped.
- **Running work:** requests and WebViews that started before a clear can't store cookies for the cleared domains again. After an import, they can't store cookies anywhere under the imported cookies' registrable domains, so an old login can't end up beside the new one. The source's cached results are dropped.
- **Open pages:** a WebView's next load starts in a new browser context, without the old cookies. A page that is already open keeps its old context: its own navigation and scripts can still send the old cookies until that context closes. A quiet page closes after `MIHON_WEBVIEW_LOAD_TIMEOUT`; one that keeps navigating, or that the extension keeps using, stays until the WebView is destroyed.
- **Shared jars:** when the source's network profile names one, the answer has `sharedCookieJar`: the other sources using it are affected too.

Some sites bind their cookies to the browser that got them. For anti-bot clearance cookies, also set the same user agent on the source's network profile.

## Jobs

Background work runs as jobs. `MihonJobsService` (admin scope) lists them, keeps their run history and runs them on request:

| Job | Does | Params | Schedule |
|---|---|---|---|
| `store-refresh` | Refreshes the stores' indexes, so updates show up. Never installs anything. Fails when a store fails to refresh (the store keeps its last good index). | `store_id`: one store only | `MIHON_STORE_REFRESH_INTERVAL` |
| `source-health` | Checks sources and records their [health](#checking-sources). Without `source_ids`: the sources whose scheduled checks are on, in `langs`, at most `sample` of them, least recently checked first. | `source_ids` (list; overrides `langs` and `sample`), `langs` (list of installed languages or `all`; default `MIHON_HEALTH_CHECK_LANGS`), `sample` (int, `0` for all; default `MIHON_HEALTH_CHECK_SAMPLE`), `steps` (list of `popular`, `latest`, `search`, `details`, `chapters`, `pages`, `image`; default `popular`) | `MIHON_HEALTH_CHECK_INTERVAL`, or `SetHealthCheckSchedule` |

```sh
curl -H "Authorization: Bearer $ADMIN" localhost:8902/v1/admin/jobs
curl -H "Authorization: Bearer $ADMIN" -X POST localhost:8902/v1/admin/jobs/source-health:run \
  -d '{"params": {"steps": "popular,latest"}}'
curl -H "Authorization: Bearer $ADMIN" localhost:8902/v1/admin/job-runs/$RUN
curl -H "Authorization: Bearer $ADMIN" "localhost:8902/v1/admin/jobs/source-health/runs?pageSize=20&status=JOB_RUN_STATUS_FAILED"
curl -H "Authorization: Bearer $ADMIN" -X POST localhost:8902/v1/admin/job-runs/$RUN:cancel
```

- **Jobs** have a stable ID, a schedule (an interval, read-only: it comes from the configuration; without one the job only runs on request), the next scheduled run, the last finished run and the params `RunJob` accepts. List params are comma-separated. A param left out gets its `default`; scheduled runs use the defaults, so they show what the schedule runs with.
- **Runs** have a status (`RUNNING`, `SUCCEEDED`, `FAILED`, `CANCELLED`, `SKIPPED`), a trigger (`SCHEDULE` or `MANUAL`, with who started it), start and finish times, a one-line result, counts such as `{"ok": 18, "failing": 2}`, and notes: the warnings and errors of the run (at most 200). A running run also reports its progress.
- **One run at a time:** `RunJob` returns the new run at once. While the job runs, another `RunJob` fails with `ALREADY_EXISTS` (HTTP 409, reason `ALREADY_RUNNING`) and the running run's ID (the `JobAlreadyRunning` detail; `currentRunId` over HTTP). A scheduled run that comes due meanwhile is recorded as `SKIPPED`.
- **Cancelling** stops a run between steps. Cancelling a run that isn't running fails with `FAILED_PRECONDITION`.
- **History** keeps the last `MIHON_JOB_HISTORY` runs per job (100). A run that was going on when the service stopped is marked `FAILED` with the message `interrupted`.

## Errors

Failures use gRPC status codes. Calls for one title of one source run one after another, as extensions may refuse to work on a title twice at once; a call whose time runs out while it waits its turn fails with `ABORTED` (HTTP 409) and no reason, and can be retried. So does a page the extension has to put back together that [waited too long for memory](deployment.md#memory). When the source (not the request) is the problem, the status carries a `google.rpc.ErrorInfo` with domain `source.panelarr` and one of these reasons:

| Reason | Meaning | gRPC | HTTP |
|---|---|---|---|
| `CLOUDFLARE_CHALLENGE` | An anti-bot challenge blocked the request and no solver passed it | `UNAVAILABLE` | 503 |
| `RATE_LIMITED` | The site rate-limited the request (with `RetryInfo`) | `RESOURCE_EXHAUSTED` | 429 |
| `SOURCE_DOWN` | The site is unreachable, timed out (also HTTP 408 and 425), failed (5xx) or sent an answer that couldn't be read, such as a web page where the extension expects JSON. If an unreadable answer keeps coming back, the site may have changed or the extension may be outdated; the service logs the source ID and the exception type, with the missing fields and their class, and the HTTP status and content type of the last answer and whether it came through the solver. When that answer was an HTTP error, or a solver's copy of a page, the reason is that error's or `CLOUDFLARE_CHALLENGE` instead | `UNAVAILABLE` | 503 |
| `NOT_FOUND` | The source, series, chapter or page doesn't exist | `NOT_FOUND` | 404 |
| `LOGIN_REQUIRED` | The site wants a login | `UNAUTHENTICATED` / `PERMISSION_DENIED` | 401 / 403 |
| `UNSUPPORTED` | This call can't work as things are: the source doesn't support it, the site turned it down with another HTTP status (405, for example), it needs a WebView the service can't provide, a page the extension works on is [too large for the service's memory](deployment.md#memory), or the extension [needs an Android class or method the service doesn't have](#what-the-service-doesnt-have). Don't retry | `UNIMPLEMENTED` | 501 |

### What the service doesn't have

The service stands in for only part of Android. An extension that reaches for a class, method or field it lacks fails with `UNSUPPORTED`, and the message names it:

```
this extension needs something the service doesn't have: android.example.Thing.method(); the site's last answer was HTTP 403
```

Extensions often get there while handling an error answer, so when the last answer of the site was an HTTP error, the message ends with it. The reason stays `UNSUPPORTED` whatever that answer was, as the same code would fail again. The service logs one warning for each extension and missing thing, with the source ID and the same text; later calls are logged at debug level.

Only the failure itself and its causes count: a missing class that another error merely suppressed, say after trying an optional way first, leaves that error's reason as it is. Something missing from the service's own code is the service's fault, and reports as such, not as `UNSUPPORTED`; so does a method or field missing from a library the service brings for extensions, such as OkHttp or jsoup.

A static initialiser fails with the missing thing only once, so the service remembers the classes that did, to name it again later. It keeps the 500 used last, for all extensions together: a failed class may be forgotten after 500 others, and a class that only refers to a forgotten one then fails as an internal error.

A WebView refused because the service can't tell which of an extension's sources it works for (see [extensions](extensions.md#webview)) adds `detail=WEBVIEW_SOURCE_UNKNOWN` to the `ErrorInfo` metadata of its `UNSUPPORTED` error. Like `detail=WEBVIEW_UNAVAILABLE` on `SOURCE_DOWN`, it refines the reason.

Store calls (`AddStore`, `RefreshStore`, `InstallFromStore`) say what failed when a store or a file it lists can't be used, with an `ErrorInfo` in domain `mihon.panelarr`: `STORE_FETCH_FAILED` (UNAVAILABLE, 503) when a download failed, `STORE_INVALID` (INVALID_ARGUMENT, 400) when the store's content can't be used or its signing key doesn't match. So an UNAVAILABLE with `STORE_FETCH_FAILED` is the store's problem, and one without a reason is this service's.

Over HTTP, errors are [problem details](https://www.rfc-editor.org/rfc/rfc9457) (`application/problem+json`):

```json
{"type": "about:blank", "title": "Service Unavailable", "status": 503, "detail": "the source answered HTTP 503",
 "code": "UNAVAILABLE", "message": "the source answered HTTP 503", "reason": "SOURCE_DOWN"}
```

`code` is the gRPC code name, `reason` the ErrorInfo reason (when there is one) and `retryAfter` the RetryInfo delay in seconds. `message` repeats `detail`. Request errors work the same way: 400 for bad input, 401 for a missing or invalid token, 403 for a missing scope, 404 for unknown ids and routes.
