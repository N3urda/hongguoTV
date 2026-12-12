// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.qtbridge

import com.hongguotv.core.ContentRepository
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TvMigrationTest {
    @get:Rule val tmp = TemporaryFolder()
    private val id = "7123456789012345678"
    private fun body(action: String,owner: String = "") = JSONObject()
        .put("action",action).put("owner_id",owner).put("value",true)
        .put("drama",JSONObject().put("series_id",id).put("title","测试"))
        .put("episode",8).put("video_id","7123456789012311111")
        .put("position",24.25).put("duration",120.5).put("completed",false)

    @Test fun legacyGuestResumeAndFavoriteSurviveReopen() {
        val file = File(tmp.root,"library.json")
        val row = body("progress").put("last_played_at",100L).put("favorite_at",123L)
        file.writeText(JSONObject().put("version",1).put("entries",JSONArray().put(row)).toString())
        val lib = TvLibrary(tmp.root)
        lib.change(body("like"))
        val result = TvLibrary(tmp.root).read().getJSONArray("entries").getJSONObject(0)
        assertEquals(24.25,result.getDouble("position"),0.0)
        assertEquals(8,result.getInt("episode"))
        assertEquals(123L,result.getLong("favorite_at"))
        assertEquals(id,result.getJSONObject("drama").getString("series_id"))
        assertEquals(1,result.getJSONArray("liked_videos").length())
    }

    @Test fun removeAndClearDoNotCrossCollections() {
        val lib = TvLibrary(tmp.root)
        listOf("favorite","like","progress").forEach { lib.change(body(it)) }
        lib.change(body("remove").put("series_id",id).put("kind","favorites"))
        lib.change(body("clear").put("kind","history"))
        val row = lib.read().getJSONArray("entries").getJSONObject(0)
        assertFalse(row.has("favorite_at"))
        assertFalse(row.has("position"))
        assertTrue(row.has("liked_at"))
        lib.change(body("clear").put("kind","likes"))
        assertEquals(0,lib.read().getJSONArray("entries").length())
    }

    @Test fun accountsAreIsolatedAndLateWritesRejected() {
        val auth = JSONObject().put("version",1).put("profile",JSONObject().put("uid","123").put("name","test"))
            .put("session",JSONObject().put("cookies",JSONObject().put("test","fixture")))
        File(tmp.root,"account.json").writeText(auth.toString())
        val profile = TvAccount(tmp.root,ContentRepository()) { JSONObject() }
        assertTrue(profile.status().getBoolean("logged_in"))
        profile.library.change(body("progress","123"))
        profile.action("logout",JSONObject())
        assertTrue(runCatching { profile.change(body("progress","123")) }.isFailure)
        assertEquals(0,profile.library.read().getJSONArray("entries").length())
        assertEquals(1,TvLibrary(tmp.root,"123").read().getJSONArray("entries").length())
        assertFalse(TvAccount(tmp.root,ContentRepository()) { JSONObject() }.status().getBoolean("logged_in"))
    }

    @Test fun malformedLibraryNeverOverwritten() {
        val file = File(tmp.root,"library.json")
        file.writeText("{broken")
        assertTrue(runCatching { TvLibrary(tmp.root).change(body("progress")) }.isFailure)
        assertEquals("{broken",file.readText())
    }

    @Test fun fullDownloadIsBoundedAndPartialFilesAreRemoved() {
        val dir = tmp.newFolder()
        val cache = FullMedia(dir)
        assertTrue(runCatching { cache.download(id,9) { "short".byteInputStream() } }.isFailure)
        assertTrue(dir.listFiles()!!.isEmpty())
        assertEquals("full",cache.download(id,4) { "full".byteInputStream() }.readText())
        FullMedia(dir)
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun realLoopbackRequiresAccessAndCommitsOnlyValidRequests() {
        val url = QtBackend.start(tmp.root.absolutePath)
        fun call(path: String, body: JSONObject?=null, base: String=url, status: Int=200): JSONObject {
            val conn = URI.create(base+"/api/v1/"+path).toURL().openConnection() as HttpURLConnection
            conn.readTimeout = 4000
            if (body!=null) {
                conn.doOutput=true
                conn.setRequestProperty("Content-Type","application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            assertEquals(status,conn.responseCode)
            val stream = if(status==200) conn.inputStream else conn.errorStream
            return JSONObject(stream.bufferedReader().use { it.readText() })
        }
        call("library",base=url.substringBeforeLast('/'),status=404)
        call("library?ack=1",body("progress"))
        call("library",body("favorite"))
        call("library",body("progress","321"),status=503)
        val entry = call("library").getJSONObject("data").getJSONArray("entries").getJSONObject(0)
        assertEquals(24.25,entry.getDouble("position"),0.0)
        assertTrue(entry.getLong("favorite_at")>0)
        assertFalse(call("account").getJSONObject("data").getBoolean("logged_in"))
        call("no-route",status=404)
    }
}
