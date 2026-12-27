package io.github.ccch1mneyyy.dsh_app.phone

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

class BrickGuardTest {
    @Test
    fun sharedVectorsMatchAcrossBothGuards() {
        val stream = javaClass.classLoader!!.getResourceAsStream("brick-guard-cases.json")!!
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = JSONArray(text)
        assert(arr.length() >= 40)
        for (i in 0 until arr.length()) {
            val c = arr.getJSONObject(i)
            val missing = mutableSetOf<String>()
            val mj = c.optJSONArray("missingPartitions")
            if (mj != null) for (j in 0 until mj.length()) missing.add(mj.getString(j))
            val env = BrickGuard.Env(
                blUnlocked = c.getBoolean("bl"),
                slot = "_a",
                partitionExists = { label -> label !in missing },
                canonicalPath = { p -> p },
            )
            val got = when (val v = BrickGuard.decide(c.getString("cmd"), env)) {
                is BrickGuard.Verdict.Allow -> "Allow"
                is BrickGuard.Verdict.Block -> "Block"
                is BrickGuard.Verdict.Confirm -> {
                    assertEquals(BrickGuard.CARD_TITLE, v.title)
                    assert(v.postNote.isNotBlank())
                    assert(v.sentence.contains("操作类型：")) { v.sentence }
                    "Confirm"
                }
            }
            assertEquals("case #${i + 1} (${c.getString("name")}): ${c.getString("cmd")}", c.getString("expect"), got)
            if (c.has("needsBl")) {
                assertEquals(
                    "needsBl #${i + 1} (${c.getString("name")})",
                    c.getBoolean("needsBl"),
                    BrickGuard.needsBlState(c.getString("cmd")),
                )
            }
        }
    }
}
