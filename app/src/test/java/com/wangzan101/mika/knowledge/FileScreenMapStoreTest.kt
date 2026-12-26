package com.wangzan101.mika.knowledge

import com.wangzan101.mika.core.screen.map.ScreenGraph
import com.wangzan101.mika.core.screen.map.ScreenNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileScreenMapStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun node(id: String) = ScreenNode(id = id, app = "com.example.app", anchors = mapOf(id to 1))
    private fun graph(vararg ids: String) = ScreenGraph("com.example.app", ids.associate { it to node(it) }, schemaVersion = ScreenGraph.CURRENT_SCHEMA_VERSION)

    @Test fun roundTrip() {
        val store = FileScreenMapStore(tmp.root)
        val g = graph("A", "B")
        store.save("com.example.app", g)
        assertEquals(g, store.load("com.example.app"))
    }

    @Test fun loadMissingReturnsNull() {
        assertNull(FileScreenMapStore(tmp.root).load("com.nope"))
    }

    @Test fun legacySchemaV1IsDiscarded() {
        val dir = File(tmp.root, "knowledge/apps/com.example.app").apply { mkdirs() }
        File(dir, "screens.json").writeText("""{"app":"com.example.app","nodes":{"A":{"id":"A","app":"com.example.app","anchors":{"Home":1}}}}""")
        assertNull(FileScreenMapStore(tmp.root).load("com.example.app"))
    }

    @Test fun atomicUpdateTransformsInPlace() {
        val store = FileScreenMapStore(tmp.root)
        store.save("com.example.app", graph("A"))
        val updated = store.update("com.example.app") { g -> g.copy(nodes = g.nodes + ("B" to node("B"))) }
        assertEquals(setOf("A", "B"), updated?.nodes?.keys)
        assertEquals(setOf("A", "B"), store.load("com.example.app")?.nodes?.keys)
    }

    @Test fun corruptFileReturnsNullNotThrow() {
        val store = FileScreenMapStore(tmp.root)
        store.save("com.example.app", graph("A"))
        val f = File(tmp.root, "knowledge/apps/com.example.app/screens.json")
        f.writeText("{ 不是 json")
        assertNull(store.load("com.example.app"))
    }

    @Test fun atomicWriteLeavesNoTempAndReplacesWholeFile() {
        val store = FileScreenMapStore(tmp.root)
        store.save("com.example.app", graph("A"))
        val dir = File(tmp.root, "knowledge/apps/com.example.app")
        // 写完整后不残留 .tmp
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        // 再存一个不同内容 → 读到的是完整的新图，不是半写
        store.save("com.example.app", graph("B"))
        assertEquals(setOf("B"), store.load("com.example.app")!!.nodes.keys)
    }

    @Test fun appsListsSavedApps() {
        val store = FileScreenMapStore(tmp.root)
        store.save("com.a", ScreenGraph("com.a", emptyMap(), schemaVersion = ScreenGraph.CURRENT_SCHEMA_VERSION))
        store.save("com.b", ScreenGraph("com.b", emptyMap(), schemaVersion = ScreenGraph.CURRENT_SCHEMA_VERSION))
        assertEquals(setOf("com.a", "com.b"), store.apps().toSet())
    }
}
