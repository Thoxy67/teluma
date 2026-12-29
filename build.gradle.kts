// The Android plugin compiles Kotlin itself, with the version it brings (2.2.10 with 9.5.3) unless a newer one is named here.
buildscript {
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0") }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
}
