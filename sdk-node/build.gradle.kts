// The headless seller client: the tracker loop on Node.js, with no browser and no UI. A trader runs one
// process per Steam account next to their bot; the bot pushes it the DMarket Trading API key and a Steam
// access token over a local management API, and nothing secret is written to disk.
//
//   commonMain — the product shell over :core's headless tracker: config, health, the log and the management
//                API's routing. The tracker itself (the loop, the pushed secrets, request signing) is :core's.
//                Unit-tested on the JVM and on Node (commonTest).
//   jsMain     — the Node actuals: the HTTP listener, the cgroup reads and the process entry point. File-backed
//                storage and the prover processes are the headless JS library's (:headless-js).
//
// Not published yet: packaging (the Node single-executable build, the container image) comes with the
// distribution work.

plugins {
    id("dmarket.kmp.library")
}

kotlin {
    js {
        nodejs {
            // A prover-process test forks a child and waits on its deadlines; mocha's 2 s default is shorter.
            testTask { useMocha { timeout = "30s" } }
        }
        binaries.executable()
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core"))
            implementation(project(":domain"))
            // The file-backed device store comes from the headless JS library, which owns it.
            implementation(project(":headless-js"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            // The platform hands the tracker an optional Ktor engine (a mock one in tests); :core keeps Ktor as
            // an `implementation` dependency, so it is declared here for that type to resolve.
            implementation(libs.ktor.client.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
        jsMain.dependencies {
            implementation(libs.ktor.client.js)
        }
    }
}

// A Node.js process only. The shared convention adds a browser target for :core's extension distribution, and its
// webpack bundle of this executable cannot resolve the `node:` imports of the headless library's `undici`.
tasks
    .matching {
        it.name in
            setOf(
                "jsBrowserProductionWebpack",
                "jsBrowserDevelopmentWebpack",
                "jsBrowserDistribution",
                "jsBrowserDevelopmentExecutableDistribution",
            )
    }.configureEach { enabled = false }

// The production executable laid out the way an installer lays it out: the bundle in one directory and its `ws`
// dependency in the `node_modules` next to it. A confined prover child test runs this very file, so the grant the
// pool works out for a CommonJS executable is exercised against the real thing.
val proverChildLayout =
    tasks.register<Sync>("proverChildLayout") {
        dependsOn("jsProductionExecutableCompileSync", ":kotlinNpmInstall")
        from(layout.buildDirectory.dir("compileSync/js/main/productionExecutable/kotlin")) { into("app") }
        from(rootProject.layout.buildDirectory.dir("js/node_modules/ws")) { into("node_modules/ws") }
        into(layout.buildDirectory.dir("prover-child-layout"))
    }

tasks.named<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>("jsNodeTest") {
    dependsOn(proverChildLayout, ":headless-js:headlessDistUnderTest")
    // The tests read both trees from disk, so a change to either must rerun them rather than reuse a stale result.
    inputs
        .dir(rootProject.layout.buildDirectory.dir("js/headless-dist-under-test"))
        .withPropertyName("headlessDistUnderTest")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .files(proverChildLayout)
        .withPropertyName("proverChildLayout")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The Node the tests run on is an input too: a run on another Node release must not reuse this one's result. Read
    // lazily, so a version an init script sets after this file is evaluated is the one recorded.
    inputs.property(
        "nodeVersion",
        project.extensions
            .getByName<org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec>("kotlinNodeJsSpec")
            .version,
    )
    // The prover's `pkg/` and `transport/`: the confined child opens its notary connection only after loading them.
    environment("SDK_NODE_PROVER_ASSETS", rootProject.layout.buildDirectory.dir("js/headless-dist-under-test").get().asFile.absolutePath)
    environment(
        "SDK_NODE_EXECUTABLE",
        layout.buildDirectory
            .file("prover-child-layout/app/dmarket-p2p-tracker-core-sdk-node.js")
            .get()
            .asFile.absolutePath,
    )
}
