# libmpv-89ed62f.aar

[libmpv-android](https://github.com/jarnedemeulemeester/libmpv-android) at commit 89ed62f414b390f6de1a962020746143a4f9b9db
(2026-12-01), as built by the project's own CI (run 46675907583, artifact `libmpv-release.aar`): the API of 1.1.0 with mpv 0.42.0,
FFmpeg 9.1, libplacebo 7.387.0, libass 0.17.5 and dav1d 1.5.5. GPL-3.0-or-later, sources at that commit.

Its SHA-256 is in `SHA256SUMS`, which the workflows check. For another build: put the file here, name it in `SHA256SUMS`, here and in
app/build.gradle.kts, and remove the old one.

To go back to a published version: `implementation("dev.jdtech.mpv:libmpv:<version>")` in app/build.gradle.kts, and empty this folder (the check of `.forgejo/actions/android` goes with it).
