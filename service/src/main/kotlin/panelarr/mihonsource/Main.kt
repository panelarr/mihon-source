// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource

import android.webkit.WebView
import io.grpc.protobuf.services.ProtoReflectionServiceV1
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import panelarr.mihonsource.api.ClientsApi
import panelarr.mihonsource.api.ExtensionsApi
import panelarr.mihonsource.api.IntegrationsApi
import panelarr.mihonsource.api.JobsApi
import panelarr.mihonsource.api.SourceCookiesApi
import panelarr.mihonsource.api.SourcePluginApi
import panelarr.mihonsource.api.StoresApi
import panelarr.mihonsource.auth.AdminToken
import panelarr.mihonsource.auth.AuthInterceptor
import panelarr.mihonsource.auth.Authenticator
import panelarr.mihonsource.auth.ClientRegistry
import panelarr.mihonsource.auth.Scopes
import panelarr.mihonsource.compat.AndroidHost
import panelarr.mihonsource.compat.ImageMemory
import panelarr.mihonsource.compat.ImageWork
import panelarr.mihonsource.compat.WebCookieStores
import panelarr.mihonsource.compat.WebViewRefusals
import panelarr.mihonsource.config.AppConfig
import panelarr.mihonsource.extension.DateFormatRewriter
import panelarr.mihonsource.extension.ExtensionIcons
import panelarr.mihonsource.extension.ExtensionInstaller
import panelarr.mihonsource.extension.ExtensionListener
import panelarr.mihonsource.extension.ExtensionManager
import panelarr.mihonsource.extension.ExtensionSourceFinder
import panelarr.mihonsource.extension.HostedSource
import panelarr.mihonsource.healthcheck.healthcheck
import panelarr.mihonsource.healthcheck.healthcheckUrl
import panelarr.mihonsource.http.ApiServer
import panelarr.mihonsource.http.CacheControlInterceptor
import panelarr.mihonsource.http.HttpAuth
import panelarr.mihonsource.http.IconService
import panelarr.mihonsource.http.ImageService
import panelarr.mihonsource.http.OpsService
import panelarr.mihonsource.http.SpaFiles
import panelarr.mihonsource.http.UploadService
import panelarr.mihonsource.jobs.JobRunner
import panelarr.mihonsource.metrics.Metrics
import panelarr.mihonsource.mihon.HealthCheckSchedule
import panelarr.mihonsource.mihon.HealthCheckSchedules
import panelarr.mihonsource.mihon.MihonHost
import panelarr.mihonsource.mihon.MihonInstantiator
import panelarr.mihonsource.mihon.MihonSources
import panelarr.mihonsource.mihon.ResultCache
import panelarr.mihonsource.mihon.SourceHealthJob
import panelarr.mihonsource.mihon.SourceHealthService
import panelarr.mihonsource.mihon.SourceProber
import panelarr.mihonsource.net.Downloader
import panelarr.mihonsource.network.FileIntegrationsStore
import panelarr.mihonsource.network.JarCookieStore
import panelarr.mihonsource.network.ProfileResolver
import panelarr.mihonsource.network.PushedProfiles
import panelarr.mihonsource.network.SolverClient
import panelarr.mihonsource.network.SourceNetworks
import panelarr.mihonsource.secret.SecretBox
import panelarr.mihonsource.store.StoreIcons
import panelarr.mihonsource.store.StoreManager
import panelarr.mihonsource.store.StoreReader
import panelarr.mihonsource.store.StoreRefreshJob
import panelarr.mihonsource.webview.BrowserSettings
import panelarr.mihonsource.webview.CdpBrowser
import panelarr.mihonsource.webview.CdpWebViewProvider
import panelarr.mihonsource.webview.WebViewSourceSettings
import panelarr.mihonsource.webview.WebViewSources
import java.nio.file.Files
import kotlin.system.exitProcess

/** Name the service reports about itself. */
const val SERVICE_NAME = "mihon-source"

private val log = LoggerFactory.getLogger("panelarr.mihonsource")

/** Everything the service is made of, wired together. Tests start it on a random port. */
class Application(
    val config: AppConfig,
) {
    private val dataDir = config.dataDir
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val adminToken: AdminToken
    val clients: ClientRegistry
    val extensions: ExtensionManager
    val networks: SourceNetworks
    val metrics = Metrics()

    private val browserSettings =
        BrowserSettings(dataDir.resolve("config/browser.json"), config.webView, config.webViewLimits, metrics)

    /**
     * The optional browser service for WebView sources: the stored address, or else
     * `MIHON_WEBVIEW_URL`, and what SetBrowser says after that. Everything below asks it when
     * it needs to know.
     */
    val browsers = browserSettings.browsers

    /** The browser service in use; null when there's none. */
    val webView: CdpBrowser? get() = browsers.current

    /** Backs `android.webkit.WebView` with the browser; while there's none, WebViews can't be created. */
    private val webViewProvider: CdpWebViewProvider

    /** Keeps `CookieManager` in each source's own jar while a browser is configured. */
    private val cookieStores: WebCookieStores
    private val refusedForNoBrowser: WebViewRefusals

    /** Finds the source behind a WebView or `CookieManager` used on a thread of the extension's own. */
    private val sourceFinder: ExtensionSourceFinder

    /** Identifies this run of the service (Health.instance_id). */
    val instanceId: String =
        java.util.UUID
            .randomUUID()
            .toString()
    val jobs: JobRunner
    private val server: ApiServer

    @Volatile
    private var ready = false

    init {
        Files.createDirectories(dataDir)
        adminToken = AdminToken.load(dataDir.resolve("auth"), config.adminToken)
        clients = ClientRegistry(dataDir.resolve("auth"))
        val authenticator = Authenticator(adminToken, clients)

        val secrets = SecretBox.load(dataDir.resolve("secret.key"), config.secretKey)
        val integrations = FileIntegrationsStore(dataDir.resolve("config"))
        val resolver = ProfileResolver(integrations, secrets)
        networks = SourceNetworks(resolver, dataDir.resolve("cookies"), SolverClient(Downloader.defaultClient(), metrics))
        integrations.addListener(networks::configurationChanged)
        ImageWork.memory = ImageMemory.forHeap(Runtime.getRuntime().maxMemory(), config.cacheMaxBytes)
        MihonHost.install(dataDir, networks)
        val sourceSettings =
            WebViewSources { id ->
                val network = networks.forSource(id)
                WebViewSourceSettings(network.profile().proxy, network::userAgentFor, network.jar())
            }
        webViewProvider =
            CdpWebViewProvider(
                browsers::current,
                config.webViewLimits.loadTimeout,
                sourceSettings,
                onSourceUnknown = { metrics.webViewRefusal("source_unknown") },
            ) {
                sourceFinder.candidates()
            }
        cookieStores =
            object : WebCookieStores {
                override fun forSource(sourceId: Long) = JarCookieStore { networks.forSource(sourceId).jar() }

                // Without a browser, CookieManager stays the shared in-memory store it always was.
                override fun active() = browsers.configured
            }
        AndroidHost.webViewProvider = webViewProvider
        AndroidHost.cookieStores = cookieStores

        extensions = ExtensionManager(dataDir.resolve("extensions"), MihonInstantiator(), transform = DateFormatRewriter::rewrite)
        sourceFinder = ExtensionSourceFinder(extensions)
        AndroidHost.sourceFinder = sourceFinder
        // On a thread of the extension's own, any of its sources may be the one that asked.
        refusedForNoBrowser =
            WebViewRefusals { sourceId ->
                metrics.webViewRefusal("no_browser")
                val asking = sourceId?.let(::listOf) ?: sourceFinder.candidates()
                asking.forEach { webViewProvider.missing.record(it, WebView.MESSAGE_UNSUPPORTED) }
            }
        AndroidHost.webViewRefusals = refusedForNoBrowser
        val installer =
            ExtensionInstaller(extensions, Downloader(), config.maxExtensionBytes) { sourceIds ->
                sourceIds.forEach { id ->
                    AndroidHost.deleteSourcePreferences(id)
                    networks.deleteCookies(id)
                    integrations.assign(id, null)
                    integrations.setPushed(id, null)
                }
            }
        runBlocking { extensions.loadAll() }
        val downloader = Downloader()
        val iconFetcher: suspend (String) -> ByteArray? = { url ->
            runCatching { downloader.fetch(url, ExtensionIcons.MAX_BYTES.toLong()) }.getOrNull()?.takeIf {
                ExtensionIcons.contentType(it) !=
                    null
            }
        }
        val stores = StoreManager(dataDir.resolve("stores"), StoreReader(downloader), extensions, installer, iconFetcher)
        val storeIcons = StoreIcons(dataDir.resolve("cache/store-icons"), stores, downloader)

        metrics.extensionGauges(
            loaded = { extensions.list().count { it.loaded } },
            failed = { extensions.list().count { !it.loaded } },
            sources = { extensions.sources().size },
        )
        val sources = MihonSources(extensions, metrics, browser = browsers)
        val prober = SourceProber(sources, browsers)
        val health = SourceHealthService(dataDir.resolve("config/source-health.json"), metrics)
        val healthSchedules =
            HealthCheckSchedules(
                dataDir.resolve("config/health-check-schedule.json"),
                HealthCheckSchedule(config.healthCheckInterval, config.healthCheckLangs, config.healthCheckSample),
            )
        jobs =
            JobRunner(
                dataDir.resolve("jobs"),
                listOf(
                    StoreRefreshJob(stores, config.storeRefreshInterval),
                    SourceHealthJob(sources, prober, health, healthSchedules),
                ),
                scope,
                keep = config.jobHistory.coerceAtLeast(1),
                metrics = metrics,
            )
        healthSchedules.addListener { jobs.reschedule(SourceHealthJob.ID) }
        sources.webViewOutage = webViewProvider.outages::since
        sources.webViewRefusal = webViewProvider.refusals::since
        sources.webViewMissing = webViewProvider.missing::since
        sources.healthOf = health::get
        sources.checksEnabled = health::enabled
        val metricsService = OpsService.metrics(metrics::scrape)
        val cache =
            ResultCache(
                ttls = config.cacheTtls.mapKeys { ResultCache.Kind.valueOf(it.key.uppercase()) },
                maxBytes = config.cacheMaxBytes,
                metrics = metrics,
            )
        // A profile or assignment change can change any source's results.
        integrations.addListener(cache::clear)
        // So can another browser, or none. Later calls also mustn't join one that's ending because of the change.
        browsers.addListener { extensions.sources().forEach { cache.invalidate(it.id) } }
        extensions.addListener(
            object : ExtensionListener {
                override fun onSourcesAdded(sources: List<HostedSource>) = sources.forEach { cache.invalidate(it.id) }

                override fun onSourcesRemoved(sources: List<HostedSource>) = sources.forEach { cache.invalidate(it.id) }
            },
        )
        server =
            ApiServer(
                host = config.host,
                port = config.port,
                services =
                    listOf(
                        SourcePluginApi(
                            sources,
                            PushedProfiles(integrations, secrets),
                            cache,
                            failedExtensions = { extensions.list().count { !it.loaded } },
                            instanceId = instanceId,
                            profiles = resolver::resolve,
                            browserStatus = { browsers.check()?.second },
                        ),
                        ExtensionsApi(extensions, installer, sources, prober, health, healthSchedules),
                        StoresApi(stores),
                        JobsApi(jobs),
                        ClientsApi(clients),
                        IntegrationsApi(
                            integrations,
                            resolver,
                            secrets,
                            { extensions.sources().map { it.id } },
                            browserSettings,
                            SourceCookiesApi(sources, networks, cache),
                        ),
                        // Lets tools such as grpcurl discover the API. Needs the admin scope.
                        ProtoReflectionServiceV1.newInstance(),
                    ),
                interceptors = listOf(AuthInterceptor(authenticator), CacheControlInterceptor()),
                routes =
                    mapOf(
                        "/healthz" to OpsService.liveness(),
                        "/readyz" to OpsService.readiness { ready },
                        "/metrics" to HttpAuth(metricsService, authenticator, Scopes.METRICS),
                        "/v1/sources/{sourceId}/image" to HttpAuth(ImageService(sources, scope), authenticator, Scopes.SOURCES_READ),
                        "/v1/admin/extensions/upload" to HttpAuth(UploadService(installer, scope), authenticator, Scopes.ADMIN),
                        "/v1/sources/{sourceId}/icon" to
                            HttpAuth(IconService.forSources(extensions, scope), authenticator, Scopes.SOURCES_READ),
                        "/v1/admin/extensions/{pkgName}/icon" to
                            HttpAuth(IconService.forExtensions(extensions, scope), authenticator, Scopes.ADMIN),
                        "/v1/admin/stores/{storeId}/extensions/{pkgName}/icon" to
                            HttpAuth(IconService.forStores(storeIcons, scope), authenticator, Scopes.ADMIN),
                    ),
                // Base64 in JSON makes uploads a third larger.
                maxRequestLength = config.maxExtensionBytes * 4 / 3 + REQUEST_OVERHEAD,
                spa = SpaFiles.find(config.adminDir),
                metricsPort = config.metricsPort,
                metrics = metricsService,
                meterRegistry = metrics.registry,
            )
    }

    /** Starts serving and returns the bound port. */
    fun start(): Int =
        server.start().also {
            ready = true
            jobs.startSchedules()
        }

    /** The bound separate metrics port, if one was configured. */
    fun metricsPort(): Int? = server.metricsLocalPort()

    fun stop() {
        jobs.stop()
        server.stop().join()
        extensions.close()
        if (AndroidHost.webViewProvider === webViewProvider) AndroidHost.webViewProvider = null
        if (AndroidHost.webViewRefusals === refusedForNoBrowser) AndroidHost.webViewRefusals = null
        if (AndroidHost.cookieStores === cookieStores) AndroidHost.cookieStores = null
        if (AndroidHost.sourceFinder === sourceFinder) AndroidHost.sourceFinder = null
        browsers.close()
        scope.cancel()
    }

    private companion object {
        const val REQUEST_OVERHEAD = 1024L * 1024
    }
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "healthcheck") {
        exitProcess(healthcheck(args.getOrNull(1) ?: healthcheckUrl(System.getenv())))
    }
    checkTempDir()
    val app = Application(AppConfig.fromEnv())
    val port = app.start()
    Runtime.getRuntime().addShutdownHook(Thread { app.stop() })
    log.info("{} {} listening on {}:{} (data in {})", SERVICE_NAME, BuildInfo.version, app.config.host, port, app.config.dataDir)
    app.webView?.let { log.info("Browser service for WebView sources configured at {}", it.address) }
    app.adminToken.generated?.let { token ->
        // Printed once, to stdout rather than the log, so it isn't kept in log files.
        println(
            """
            |
            |================================================================
            | Generated admin token (shown only now, stored only as a hash):
            |   $token
            | Set MIHON_ADMIN_TOKEN to use your own token instead.
            |================================================================
            |
            """.trimMargin(),
        )
    }
}
