package com.thoxy.teluma

import com.thoxy.teluma.player.LocalMedia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class LocalMediaTest {
    private val rec = "/storage/emulated/0/Download/Teluma/Recordings/20261203-0906 BBC One _ émission n_113 #1?.ts"

    @Test fun pathsOfFileAddresses() {
        // what the recordings screens pass: File.toURI() (file:/, escaped), and Uri.fromFile()'s file:///
        assertEquals(rec, LocalMedia.path(File(rec).toURI().toString()))
        assertEquals(rec, LocalMedia.path(File(rec).toURI().toASCIIString()))
        assertEquals("/sdcard/a b.ts", LocalMedia.path("file:///sdcard/a%20b.ts"))
        assertEquals("/sdcard/a b.ts", LocalMedia.path("FILE://localhost/sdcard/a%20b.ts"))
        assertEquals(rec, LocalMedia.path(rec))
        // the app's own folder
        assertEquals("/storage/emulated/0/Android/data/com.thoxy.teluma/files/Movies/recordings/x.ts",
            LocalMedia.path("file:/storage/emulated/0/Android/data/com.thoxy.teluma/files/Movies/recordings/x.ts"))
    }

    @Test fun notLocal() {
        assertNull(LocalMedia.path("http://127.0.0.1:8765/live/u/p/1.ts"))
        assertNull(LocalMedia.path("content://com.android.externalstorage.documents/document/primary%3AMovies%2Fa.ts"))
        assertNull(LocalMedia.path("file://server/share/a.ts"))
        assertNull(LocalMedia.path("file:relative.ts"))
        assertNull(LocalMedia.path("relative.ts"))
    }

    @Test fun decodeKeepsPlusAndBadEscapes() {
        assertEquals("/a+b c%zz%", LocalMedia.decode("/a+b%20c%zz%"))
        assertEquals("/É", LocalMedia.decode("/%C3%89"))
    }

    @Test fun mpvGetsADescriptorForLocalFilesAndDocuments() {
        val opened = ArrayList<String>()
        val open: (String) -> Int? = { opened += it; 42 }
        assertEquals("fdclose://42", LocalMedia.mpvTarget(File(rec).toURI().toString(), open))
        assertEquals("fdclose://42", LocalMedia.mpvTarget("content://com.thoxy.teluma.recordings/7", open))
        assertEquals(listOf(rec, "content://com.thoxy.teluma.recordings/7"), opened)
        // streams go as they are, without opening anything
        assertEquals("http://h/1.ts", LocalMedia.mpvTarget("http://h/1.ts", open))
        assertEquals("rtsp://h/1", LocalMedia.mpvTarget("rtsp://h/1", open))
        assertEquals(2, opened.size)
        // not openable here (no permission...): mpv gets the decoded path, never file:/ that it reads as a relative name
        assertEquals(rec, LocalMedia.mpvTarget(File(rec).toURI().toString()) { null })
        assertEquals(rec, LocalMedia.mpvTarget(File(rec).toURI().toString()) { throw SecurityException("denied") })
    }
}
