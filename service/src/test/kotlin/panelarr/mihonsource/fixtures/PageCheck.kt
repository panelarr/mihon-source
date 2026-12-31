// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.fixtures

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import okio.Buffer
import panelarr.source.v1.SourcePluginServiceGrpcKt.SourcePluginServiceCoroutineStub
import panelarr.source.v1.fetchImageRequest
import panelarr.source.v1.listSourcesRequest
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * Asks the built service for several cut-up pages at once, which the lib 1.6 test extension puts
 * back together in memory, with the result cache full. Prints how many calls failed, whether the
 * service ended and the most memory it took. See CONTRIBUTING.md.
 *
 * The environment can change the limit and the options, see [BuiltService].
 */
object PageCheck {
    private const val WIDTH = 2000
    private const val HEIGHT = 3000
    private const val HUGE_SIDE = 20_000
    private const val SERIES = 3000
    private const val BUSY_SERIES = 600
    private const val KB = 1024
    private val CALL_TIMEOUT = Duration.ofSeconds(150)
    private const val WATCH_MILLIS = 20L
    private const val END_SECONDS = 3L

    /** A JPEG with enough noise to be as large as a scanned page, the same every time. */
    private fun page(): ByteArray {
        val image = BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB)
        val random = java.util.Random(1)
        for (y in 0 until HEIGHT) {
            for (x in 0 until WIDTH) {
                val grey = ((x / 40 + y / 60) % 2) * 160 + random.nextInt(48)
                image.setRGB(x, y, grey * 0x010101)
            }
        }
        return encoded(image, "jpeg")
    }

    /** A small file of a huge picture: 400 million pixels, all black. */
    private fun hugePage() = encoded(BufferedImage(HUGE_SIDE, HUGE_SIDE, BufferedImage.TYPE_BYTE_BINARY), "png")

    private fun encoded(
        image: BufferedImage,
        format: String,
    ) = ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()

    /**
     * Arguments: pages at once (6), rounds (6), and one of `huge`, for a huge picture instead of a page, which
     * has to be refused, or `busy`, for a check of [BUSY_SERIES] other series beside each round.
     */
    @JvmStatic
    fun main(args: Array<String>) {
        val atOnce = args.getOrNull(0)?.toInt() ?: 6
        val rounds = args.getOrNull(1)?.toInt() ?: 6
        val mode = args.getOrNull(2)
        val image = if (mode == "huge") hugePage() else page()
        val passed =
            FakeSite().use { site ->
                site.override = { request ->
                    val answer =
                        if (request.url.encodedPath.startsWith("/scrambled/")) {
                            MockResponse.Builder().body(Buffer().write(image)).build()
                        } else {
                            ChapterSite.respond(request)
                        }
                    answer.also { site.forget() }
                }
                // Two processors, so that machines with many don't measure something else.
                BuiltService.start(site, "-XX:ActiveProcessorCount=2").use { run(it, site.baseUrl, atOnce, rounds, mode) }
            }
        exitProcess(if (passed) 0 else 1)
    }

    private fun run(
        service: BuiltService,
        site: String,
        atOnce: Int,
        rounds: Int,
        mode: String?,
    ): Boolean =
        runBlocking {
            val client = service.install().responseTimeout(CALL_TIMEOUT)
            val sources = client.build(SourcePluginServiceCoroutineStub::class.java)
            val list = sources.listSources(listSourcesRequest { }).sourcesList
            val check = ChapterCheck(sources, list)
            check.run((0 until SERIES).map { "title-$it" })
            val source = list.first { "16" in it.name }
            var peak = 0L
            val watch = Thread { peak = peakResident(service.process) }.apply { start() }
            var calls = 0
            val failures = mutableListOf<String>()
            var round = 0
            val started = System.nanoTime()
            while (round < rounds && service.process.isAlive) {
                val results =
                    coroutineScope {
                        if (mode == "busy") {
                            launch {
                                runCatching { check.run((0 until BUSY_SERIES).map { "busy-$round-$it" }) }
                                    .onFailure { failures += "chapters: ${it.message}" }
                            }
                        }
                        (0 until atOnce)
                            .map { number ->
                                async(Dispatchers.IO) {
                                    runCatching {
                                        val answers =
                                            sources.fetchImage(
                                                fetchImageRequest {
                                                    sourceId = source.id
                                                    ref = "${site.trimEnd('/')}/scrambled/$round-$number"
                                                },
                                            )
                                        check(answers.toList().sumOf { it.chunk.size() } > 0) { "an empty page" }
                                    }
                                }
                            }.awaitAll()
                    }
                calls += results.size
                results.mapNotNullTo(failures) { it.exceptionOrNull()?.message }
                round++
            }
            val seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)
            val ended = service.process.waitFor(END_SECONDS, TimeUnit.SECONDS)
            val exit = if (ended) "ended with ${service.process.exitValue()}" else "still running"
            if (!ended) service.process.destroy()
            watch.join()
            println(
                "failed ${failures.size} of $calls calls (${atOnce * rounds} planned), service $exit, " +
                    "peak resident ${peak / KB} MB, $seconds s",
            )
            failures.groupingBy { it.take(MESSAGE) }.eachCount().forEach { (why, count) -> println("  $count x $why") }
            Files.readAllLines(service.log).filter { "Terminating due to" in it }.forEach { println("  $it") }
            val expected = if (mode == "huge") failures.count { "too large" in it } == calls else failures.isEmpty()
            expected && !ended
        }

    /** The most resident memory in KB until the process is gone. */
    private fun peakResident(process: Process): Long {
        var peak = 0L
        val status = Path.of("/proc/${process.pid()}/status")
        while (process.isAlive) {
            val now =
                runCatching {
                    Files
                        .readAllLines(status)
                        .first { it.startsWith("VmRSS:") }
                        .filter { it.isDigit() }
                        .toLong()
                }
            peak = maxOf(peak, now.getOrDefault(0))
            Thread.sleep(WATCH_MILLIS)
        }
        return peak
    }

    private const val MESSAGE = 100
}
