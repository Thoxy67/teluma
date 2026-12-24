package com.thoxy.teluma

import com.thoxy.teluma.feature.link.RelaySession
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Closing a relay frees the provider's connection at once, even when the provider stalls (GATE-02). */
class RelayCloseTest {
    @Test fun closeDisconnectsAStalledUpstream() {
        val server = ServerSocket(0)
        val gone = CountDownLatch(1)
        Thread {
            val s = server.accept()
            s.getInputStream().let { i -> val b = ByteArray(4096); i.read(b) }
            val o = s.getOutputStream()
            o.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n\r\n".toByteArray())
            o.write(ByteArray(188 * 8) { if (it % 188 == 0) 0x47 else 1 }); o.flush()
            // then nothing: a stalled provider; the relay's close must end this connection
            try { if (s.getInputStream().read() < 0) gone.countDown() } catch (_: Throwable) { gone.countDown() }
        }.apply { isDaemon = true }.start()
        val r = RelaySession("tok", "ch", "http://127.0.0.1:${server.localPort}/live.ts", mapOf("User-Agent" to "t"))
        assertTrue(r.open())
        Thread.sleep(300)
        val t0 = System.currentTimeMillis()
        r.close()
        assertTrue("closed within 1.5 s", gone.await(1_500, TimeUnit.MILLISECONDS))
        assertTrue(System.currentTimeMillis() - t0 < 1_500)
        server.close()
    }
}
