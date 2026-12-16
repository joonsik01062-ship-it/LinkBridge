package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VaultAdminTest {
    private val sha = "a".repeat(64)
    private fun o(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p)).toBytes()

    @Test fun buildsRequestsAndRejectsBadInput() {
        assertNotNull(VaultAdmin.deleteVersion("r", "a.txt", sha, 5))
        assertNull(VaultAdmin.deleteVersion("r", "a.txt", "zz", 5))
        assertNull(VaultAdmin.deleteRel("r", "../x", false))
        val f = Json.parseObject(VaultAdmin.deleteRel("r", "dir", true)!!)
        assertEquals("dir/", (f["rel"] as Json.Str).v)
        assertEquals("delete_rel", (f["op"] as Json.Str).v)
    }

    @Test fun parsesOverviewAndWritesRetentionNumbers() {
        val files = Json.Arr(listOf(Json.Obj(linkedMapOf("rel" to Json.Str("a.txt"), "versions" to Json.num(3L), "pinned" to Json.num(1L), "catchup" to Json.num(1L), "bytes" to Json.num(300L), "latest_mtime_ms" to Json.num(9L)))))
        val lim = Json.Obj(linkedMapOf("per_file" to Json.num(30L), "versions" to Json.num(1500L), "bytes" to Json.num(4L * 1024 * 1024 * 1024), "pinned" to Json.num(50L), "one" to Json.num(2L * 1024 * 1024 * 1024)))
        val ov = VaultAdmin.parseOverview(o("status" to Json.Str("ok"), "files" to files, "versions" to Json.num(3L), "bytes" to Json.num(300L), "encrypted" to Json.Bool(true), "catchup" to Json.num(1L), "limits" to lim))!!
        assertEquals(1, ov.files.size); assertEquals(1, ov.files[0].catchup)
        val lines = VaultAdmin.retentionLines(ov)
        assertTrue(lines[0].contains("30개") && lines[0].contains("50개"))
        assertTrue(lines[1].contains("1500개") && lines[1].contains("4.0 GB"))
        assertTrue(lines[2].contains("암호화돼 있어요"))
        assertTrue(lines[3].contains("2.0 GB"))
        assertNull(VaultAdmin.parseOverview(o("status" to Json.Str("disabled"))))
    }

    @Test fun explainsResults() {
        fun r(st: String, del: Int = 0, kept: Int = 0, checked: Int = 0, bad: Int = 0) = VaultAdmin.Result(st, null, del, kept, checked, bad)
        assertEquals("3개를 지웠어요. 고정한 1개는 남겼어요.", VaultAdmin.easy(r("ok", 3, 1)))
        assertTrue(VaultAdmin.easy(r("pinned")).contains("고정"))
        assertTrue(VaultAdmin.easy(r("ok", checked = 4, bad = 1)).contains("깨진 것 1개"))
        assertTrue(VaultAdmin.originText("catchup").contains("중간 저장본은 없어요"))
    }

    @Test fun parsesVersions() {
        val items = Json.Arr(listOf(Json.Obj(linkedMapOf("sha" to Json.Str(sha), "size" to Json.num(5L), "mtime_ms" to Json.num(1L), "pinned" to Json.Bool(false), "origin" to Json.Str("catchup")))))
        val v = VaultAdmin.parseVersions(o("status" to Json.Str("ok"), "items" to items))!!
        assertEquals("catchup", v[0].origin)
    }
}
