package com.thoxy.teluma.util

/**
 * Where a debug build records each request to a server (its timings, status, bytes, who asked: the bridge's net_log,
 * docs/bridge.md). A release build's [netLog] does nothing (src/release), and R8 leaves nothing of it.
 */
interface NetLog {
    /** a request to [url] starts; [via] says who asks ("exo g3", "mpv 2", else the thread's name); its handle */
    fun begin(url: String, via: String): Any? = null
    /** the name of [h]'s server was resolved in [ms] */
    fun resolved(h: Any?, ms: Long) {}
    /** [h] answered [code] from [url] (after [redirects] redirects, -1: not known) */
    fun answered(h: Any?, code: Int, url: String, redirects: Int) {}
    /** [h]'s connection, so that [of] finds the request again */
    fun bind(h: Any?, c: java.net.HttpURLConnection) {}
    fun of(c: java.net.HttpURLConnection): Any? = null
    /** [s], the body of [h] as it comes from the wire: what it returns counts the bytes and sees the end */
    fun body(h: Any?, s: java.io.InputStream): java.io.InputStream = s
    fun read(h: Any?, n: Int) {}
    /** [h]'s connection is closed ([error]: it failed, or was cut) */
    fun end(h: Any?, error: Throwable? = null) {}
}

/** debug builds: the bridge's recorder; release builds: nothing */
val netLog: NetLog = netLogImpl()
