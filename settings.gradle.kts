pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
// the workflows keep what is already built apart from the libraries (.forgejo/actions/android)
System.getenv("GRADLE_BUILD_CACHE_DIR")?.let { dir -> buildCache { local { directory = file(dir) } } }

rootProject.name = "Teluma"
include(":app")
