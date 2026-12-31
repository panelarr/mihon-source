// SPDX-License-Identifier: GPL-3.0-or-later

// Generated Java/Kotlin code for the protos in ../proto (the admin API) and
// ../third_party/source-api/proto (the source API, pinned from source-api): messages,
// gRPC stubs and coroutine stubs. Nothing hand-written lives here.
plugins {
    id("mihon.kotlin-jvm")
    alias(libs.plugins.protobuf)
}

dependencies {
    api(libs.protobuf.kotlin)
    api(libs.grpc.protobuf)
    api(libs.grpc.stub)
    api(libs.grpc.kotlin.stub)
    api(libs.coroutines.core)

    constraints {
        // protobuf-java-util and gRPC bring in an older Guava with known vulnerabilities.
        // As an api constraint it reaches every module that uses this one.
        api(libs.guava) {
            because("Guava before 33.7.2 has known vulnerabilities")
        }
        // Armeria (armeria-core 1.42.0 and its grpc modules) brings brotli4j, and 1.23.0 has a known
        // vulnerability (GHSA-x524-jrqf-vwq6). Pin brotli4j and its artifacts to 1.24.0, the first release
        // with the fix. As an api constraint it reaches every module that uses Armeria through this one.
        // Remove this block and the brotli4j entries in gradle/libs.versions.toml once Armeria is raised to
        // 1.43.0 or later, which brings 1.24.0 itself.
        listOf(
            libs.brotli4j,
            libs.brotli4j.service,
            libs.brotli4j.native.linux.amd64,
            libs.brotli4j.native.linux.s390x,
            libs.brotli4j.native.linux.ppc64le,
            libs.brotli4j.native.linux.aarch64,
            libs.brotli4j.native.linux.armv7,
            libs.brotli4j.native.linux.riscv64,
            libs.brotli4j.native.windows.amd64,
            libs.brotli4j.native.windows.aarch64,
            libs.brotli4j.native.osx.amd64,
            libs.brotli4j.native.osx.aarch64,
        ).forEach { api(it) }
    }
}

sourceSets {
    main {
        proto {
            srcDir(rootProject.file("proto"))
            srcDir(rootProject.file("third_party/source-api/proto"))
            // Only carries options for the OpenAPI generator.
            exclude("panelarr/mihon/v1/openapi.proto")
        }
    }
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protobuf.get()}"
    }
    plugins {
        create("grpc") {
            artifact = "io.grpc:protoc-gen-grpc-java:${libs.versions.grpc.get()}"
        }
        create("grpckt") {
            artifact = "io.grpc:protoc-gen-grpc-kotlin:${libs.versions.grpcKotlin.get()}:jdk8@jar"
        }
    }
    generateProtoTasks {
        all().configureEach {
            builtins {
                create("kotlin")
            }
            plugins {
                create("grpc")
                create("grpckt")
            }
        }
    }
}

// Generated code isn't ours to lint.
tasks.withType<dev.detekt.gradle.Detekt>().configureEach { enabled = false }
configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
    filter { exclude { it.file.path.contains("/generated/") } }
}
