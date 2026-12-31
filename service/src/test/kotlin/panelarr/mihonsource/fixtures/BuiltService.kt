// SPDX-License-Identifier: GPL-3.0-or-later

package panelarr.mihonsource.fixtures

import com.google.protobuf.ByteString
import com.linecorp.armeria.client.grpc.GrpcClientBuilder
import com.linecorp.armeria.client.grpc.GrpcClients
import panelarr.mihon.v1.MihonAdminServiceGrpcKt.MihonAdminServiceCoroutineStub
import panelarr.mihon.v1.installExtensionRequest
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * The built service as its own process with the image's JVM options, for the tools that measure it.
 *
 * Environment: `MEMORY_LIMIT` stands in for the container's limit (default 1g), and
 * `MEMORY_JAVA_OPTS` replaces the image's options.
 */
class BuiltService private constructor(
    val process: Process,
    val base: String,
    private val data: Path,
) : AutoCloseable {
    val log: Path get() = data.resolve("log")

    /** Waits until it is ready, installs the test extensions and returns how to reach it. */
    suspend fun install(): GrpcClientBuilder {
        waitUntilReady()
        val client = GrpcClients.builder(base).addHeader("authorization", "Bearer $TOKEN")
        val admin = client.build(MihonAdminServiceCoroutineStub::class.java)
        listOf(TestExtensions.lib14, TestExtensions.lib16).forEach { jar ->
            admin.installExtension(
                installExtensionRequest {
                    this.data = ByteString.copyFrom(Files.readAllBytes(jar))
                    fileName = jar.fileName.toString()
                },
            )
        }
        return client
    }

    private fun waitUntilReady() {
        repeat(START_TRIES) {
            if (runCatching { URI("$base/readyz").toURL().readText() }.isSuccess) return
            Thread.sleep(START_PAUSE_MILLIS)
        }
        error("the service didn't start")
    }

    override fun close() {
        process.destroy()
        process.waitFor()
        data.toFile().deleteRecursively()
    }

    companion object {
        private const val TOKEN = "memory-check-token"
        private const val START_TRIES = 600
        private const val START_PAUSE_MILLIS = 100L

        /** Starts it against [site]; [jvmArgs] come before the image's options. */
        fun start(
            site: FakeSite,
            jvmArgs: String = "",
        ): BuiltService {
            val dockerfile = Files.readString(Path.of(System.getProperty("memory.dockerfile")))

            fun fromImage(pattern: String) =
                requireNotNull(Regex(pattern).find(dockerfile)) { "$pattern isn't in the Dockerfile" }.groupValues[1]
            val data = Files.createTempDirectory("memory-check")
            val port = ServerSocket(0).use { it.localPort }
            val builder = ProcessBuilder(System.getProperty("memory.service"))
            val options = System.getenv("MEMORY_JAVA_OPTS") ?: fromImage("JAVA_OPTS=\"([^\"]*)\"")
            val limit = System.getenv("MEMORY_LIMIT") ?: "1g"
            println("options: $options (limit $limit)")
            builder.environment().apply {
                put("JAVA_HOME", System.getProperty("java.home"))
                put("MIHON_DATA_DIR", data.toString())
                put("MIHON_PORT", port.toString())
                put("MIHON_ADMIN_TOKEN", TOKEN)
                put("JAVA_OPTS", "-XX:MaxRAM=$limit $jvmArgs $options -Dpanelarr.testext.baseUrl=${site.baseUrl}")
                putIfAbsent("MALLOC_ARENA_MAX", fromImage("MALLOC_ARENA_MAX=(\\d+)"))
            }
            val process = builder.redirectErrorStream(true).redirectOutput(data.resolve("log").toFile()).start()
            return BuiltService(process, "http://127.0.0.1:$port", data)
        }
    }
}
