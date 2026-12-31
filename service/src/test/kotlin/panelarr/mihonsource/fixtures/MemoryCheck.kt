// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.fixtures

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import panelarr.source.v1.SourcePluginServiceGrpcKt.SourcePluginServiceCoroutineStub
import panelarr.source.v1.listSourcesRequest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/** Chapter lists as long as real sites have them, for the lib 1.4 and 1.6 test extensions and series called `title-<number>`. */
object ChapterSite {
    /** Many sites have long keys. */
    private const val TAIL = "8f14e45fceea167a5a36dedd4bea2543"

    /** 10 to 390 chapters, about 130 on average; the same for a series every time. */
    fun chapters(series: Int): Int = if (series % 10 == 0) 390 else 10 + series * 37 % 180

    fun respond(request: RecordedRequest): MockResponse? {
        val path = request.url.encodedPath
        val number =
            Regex("title-(\\d+)")
                .find(path)
                ?.groupValues
                ?.get(1)
                ?.toInt() ?: return null
        val list = (chapters(number) downTo 1)
        return when {
            path.startsWith("/api/series/") && path.endsWith("/chapters") -> {
                answer(
                    "application/json",
                    list.joinToString(",", "[", "]") {
                        """{"id":"title-$number/chapter-$it-$TAIL","name":"Chapter $it: The one with number $it",""" +
                            """"number":$it,"uploaded":${1_600_000_000_000 + it * 86_400_000L},"scanlator":"Some Group"}"""
                    },
                )
            }

            path.startsWith("/html/series/") -> {
                answer(
                    "text/html",
                    list.joinToString("", "<html><body><h1>Title $number</h1><ul>", "</ul></body></html>") {
                        """<li class="chapter"><div class="row"><a href="/html/read/title-$number/chapter-$it-$TAIL" """ +
                            """data-number="$it"><span>Chapter $it: The one with number $it</span></a><span class="date">today</span></div></li>"""
                    },
                )
            }

            else -> {
                null
            }
        }
    }

    private fun answer(
        type: String,
        body: String,
    ) = MockResponse
        .Builder()
        .addHeader("Content-Type", type)
        .body(body)
        .build()
}

/**
 * Runs the built service as its own process with the image's JVM options, checks many series
 * again and again, and prints what the process takes after each check. Fails when it still
 * grows after the first few. See CONTRIBUTING.md.
 *
 * The environment can change the limit and the options, see [BuiltService].
 */
class MemoryCheck(
    private val service: BuiltService,
) {
    private val pid = service.process.pid()

    private class Sample(
        val resident: Long,
        val threads: Long,
        val classes: Long,
    )

    fun run(
        rounds: Int,
        series: Int,
        idleSeconds: Long,
    ): List<String> =
        runBlocking {
            val client = service.install()
            val sources = client.build(SourcePluginServiceCoroutineStub::class.java)
            val check = ChapterCheck(sources, sources.listSources(listSourcesRequest { }).sourcesList)
            println("after    | seconds | resident MB | heap used MB | heap kept MB | threads | classes")
            sample("start", 0)
            var settled: Sample? = null
            var settledHeap = 0L
            lateinit var last: Sample
            repeat(rounds) { round ->
                val started = System.nanoTime()
                check.run((0 until series).map { "title-$it" }) { key, count ->
                    check(count == ChapterSite.chapters(key.substringAfter('-').toInt())) { "$key has $count chapters" }
                }
                last = sample("check ${round + 1}", (System.nanoTime() - started) / NANOS)
                if (round + 1 == SETTLED) {
                    settled = last
                    settledHeap = liveHeap()
                }
            }
            if (idleSeconds > 0) {
                Thread.sleep(idleSeconds * MILLIS)
                sample("idle", idleSeconds)
            }
            val live = liveHeap()
            println("live heap after check $SETTLED: $settledHeap MB, at the end: $live MB")
            val before = settled ?: return@runBlocking emptyList()
            listOfNotNull(
                grown("live heap (MB)", settledHeap, live, MAX_HEAP_GROWTH),
                grown("resident memory (MB)", before.resident, last.resident, MAX_RESIDENT_GROWTH),
                grown("threads", before.threads, last.threads, MAX_MORE_THREADS),
                grown("classes", before.classes, last.classes, MAX_MORE_CLASSES),
            )
        }

    private fun grown(
        what: String,
        before: Long,
        after: Long,
        allowed: Long,
    ): String? = "$what grew from $before to $after".takeIf { after - before > allowed }

    private fun sample(
        name: String,
        seconds: Long,
    ): Sample {
        val (used, kept) = heap()
        val classes = jcmd("PerfCounter.print").lines().first { it.startsWith("java.cls.loadedClasses=") }.substringAfter('=')
        return Sample(status("VmRSS") / KB, status("Threads"), classes.toLong()).also {
            println("%-8s | %7d | %11d | %12d | %12d | %7d | %7d".format(name, seconds, it.resident, used, kept, it.threads, it.classes))
        }
    }

    /** What is still in use after a full collection, in MB. */
    private fun liveHeap(): Long {
        jcmd("GC.run")
        return heap().first
    }

    /** The heap's used and committed size in MB: the sum of its generations, or G1's one line. */
    private fun heap(): Pair<Long, Long> {
        val spaces = HEAP.findAll(jcmd("GC.heap_info").substringBefore("Metaspace")).map { it.groupValues }.toList()
        check(spaces.isNotEmpty()) { "couldn't read the heap's size" }
        return spaces.sumOf { it[2].toLong() } / KB to spaces.sumOf { it[1].toLong() } / KB
    }

    private fun jcmd(command: String): String =
        ProcessBuilder("${System.getProperty("java.home")}/bin/jcmd", "$pid", command)
            .start()
            .inputStream
            .bufferedReader()
            .readText()

    private fun status(name: String): Long =
        Files
            .readAllLines(Path.of("/proc/$pid/status"))
            .first { it.startsWith("$name:") }
            .filter { it.isDigit() }
            .toLong()

    companion object {
        private const val KB = 1024L
        private const val MILLIS = 1000L
        private const val NANOS = 1_000_000_000L
        private val HEAP = Regex("total (\\d+)K, used (\\d+)K")

        /** By this check the caches are full and the JVM has compiled what it will. */
        private const val SETTLED = 4
        private const val MAX_HEAP_GROWTH = 20L

        /** It goes up and down by up to 100 MB with the moment of the last collection. */
        private const val MAX_RESIDENT_GROWTH = 120L
        private const val MAX_MORE_THREADS = 20L
        private const val MAX_MORE_CLASSES = 200L

        /** Arguments: checks (12), series per check (3000), seconds to wait at the end (0). */
        @JvmStatic
        fun main(args: Array<String>) {
            val problems =
                FakeSite().use { site ->
                    site.override = { ChapterSite.respond(it).also { site.forget() } }
                    BuiltService.start(site).use { service ->
                        MemoryCheck(service).run(
                            args.getOrNull(0)?.toInt() ?: 12,
                            args.getOrNull(1)?.toInt() ?: 3000,
                            args.getOrNull(2)?.toLong() ?: 0,
                        )
                    }
                }
            problems.forEach { System.err.println("Still growing: $it") }
            exitProcess(if (problems.isEmpty()) 0 else 1)
        }
    }
}
