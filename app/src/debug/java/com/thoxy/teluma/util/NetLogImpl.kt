package com.thoxy.teluma.util

/** debug builds: every request is recorded for the bridge's net_log ([com.thoxy.teluma.bridge.NetRecorder]) */
internal fun netLogImpl(): NetLog = com.thoxy.teluma.bridge.NetRecorder
