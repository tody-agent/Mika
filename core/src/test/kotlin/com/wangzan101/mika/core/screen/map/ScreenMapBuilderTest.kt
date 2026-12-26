package com.wangzan101.mika.core.screen.map

import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.learn.replay.Anchors
import com.wangzan101.mika.core.learn.replay.Selector
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenMapBuilderTest {
    private fun nav(step: Int, tool: String, target: Selector?, before: Anchors, after: Anchors, effective: Boolean = true) =
        RunEvent.ActionTarget(atMs = step.toLong(), step = step, tool = tool, argsJson = "{}", target = target,
            before = before, after = after, effective = effective)

    @Test fun buildNavigatesBetweenTwoScreensDeterministically() {
        val app = "com.example.app"
        val a = Anchors(app, listOf("主页", "设置"))
        val b = Anchors(app, listOf("关于本机"))
        val events = listOf(
            nav(1, "phone_tap", Selector("button", "设置", null, listOf(1, 2, 3, 4), 0), a, b),
            nav(2, "phone_back", null, b, a),
        )
        val builder = ScreenMapBuilder()
        val g1 = builder.apply("run1", events)
        val g2 = builder.apply("run1", events)

        // 一张图、两屏
        assertEquals(setOf(app), g1.keys)
        val graph = g1.getValue(app)
        assertEquals(2, graph.nodes.size)

        val screenA = graph.nodes.values.first { it.anchors.containsKey("主页") }
        val screenB = graph.nodes.values.first { it.anchors.containsKey("关于本机") }

        // 屏 id 确定：不同结构不同 id
        assertTrue(screenA.id != screenB.id)
        assertEquals(2, screenA.visits)
        assertEquals(2, screenB.visits)
        assertEquals("confirmed", screenA.status)
        assertEquals("confirmed", screenB.status)

        // 转移边：A 点「设置」→ B（NAVIGATED）；B 返回 → A
        val aTrans = screenA.transitions.values.single()
        assertEquals("phone_tap", aTrans.action)
        assertEquals("设置", aTrans.target)
        assertEquals(TransitionEffect.NAVIGATED, aTrans.effect)
        assertEquals(screenB.id, aTrans.to)
        assertEquals(1, aTrans.count)

        val bTrans = screenB.transitions.values.single()
        assertEquals("phone_back", bTrans.action)
        assertEquals(null, bTrans.target)
        assertEquals(TransitionEffect.NAVIGATED, bTrans.effect)
        assertEquals(screenA.id, bTrans.to)

        // 确定性：同批 events 跑两遍，序列化后逐字节相同
        val enc = Json { prettyPrint = false }
        val s1 = enc.encodeToString(g1.mapValues { it.value.nodes })
        val s2 = enc.encodeToString(g2.mapValues { it.value.nodes })
        assertEquals(s1, s2)
    }

    @Test fun classifiesLeftAppAndStateChangeEffects() {
        val app = "com.example.app"
        val other = "com.other.app"
        val home = Anchors(app, listOf("主页"))
        val detail = Anchors(app, listOf("详情"))
        val foreign = Anchors(other, listOf("他App"))

        val events = listOf(
            nav(1, "phone_tap", Selector("button", "详情", null, listOf(0, 0, 1, 1), 0), home, detail, effective = true),
            nav(2, "phone_tap", Selector("button", "分享", null, listOf(0, 0, 1, 1), 0), detail, foreign, effective = true),
        )
        val graphs = ScreenMapBuilder().apply("run2", events)
        val graph = graphs.getValue(app)
        val homeNode = graph.nodes.values.first { it.anchors.containsKey("主页") }
        val detailNode = graph.nodes.values.first { it.anchors.containsKey("详情") }

        // 换屏导航
        assertEquals(TransitionEffect.NAVIGATED, homeNode.transitions.values.single().effect)
        assertEquals(detailNode.id, homeNode.transitions.values.single().to)
        // 跳到别的 App → LEFT_APP，to 为空
        assertEquals(TransitionEffect.LEFT_APP, detailNode.transitions.values.single().effect)
        assertEquals(null, detailNode.transitions.values.single().to)
        // 别的 App 单独一张图
        assertNotNull(graphs[other])
    }

    @Test fun stateChangeSameScreenAddsStateChangedEdge() {
        val app = "com.example.app"
        val home = Anchors(app, listOf("主页", "开关"))
        val events = listOf(
            nav(1, "phone_tap", Selector("switch", "开关", null, listOf(0, 0, 1, 1), 0), home, home, effective = true),
        )
        val graphs = ScreenMapBuilder().apply("run3", events)
        val node = graphs.getValue(app).nodes.values.single()
        assertEquals(1, node.transitions.size)
        val t = node.transitions.values.single()
        assertEquals(TransitionEffect.STATE_CHANGED, t.effect)
        assertEquals(node.id, t.to)
    }

    @Test fun v2StoresNavSelectorsSplitsSelectedTabsAndFiltersDeviceBrands() {
        val app = "com.example.app"
        val tabHome = Anchors(app, listOf("Home", "Chat"), skeleton = listOf("Home", "Chat", "Mine"), selected = listOf("Home"))
        val tabMine = Anchors(app, listOf("Home", "Chat"), skeleton = listOf("Home", "Chat", "Mine"), selected = listOf("Mine"))
        val selMine = Selector("tab", "Mine", "id/tab_mine", listOf(0, 0, 1, 1), 0, uniqueAtRecord = true)
        val selEdit = Selector("edit", "Search", "id/search", listOf(0, 0, 1, 1), 0, uniqueAtRecord = true)
        val iconA = Selector("button", "", "id/icon_a", listOf(0, 0, 1, 1), 0, uniqueAtRecord = true)
        val iconB = Selector("button", "", "id/icon_b", listOf(0, 0, 1, 1), 1, uniqueAtRecord = true)
        val events = listOf(
            nav(1, "phone_tap", selMine, tabHome, tabMine),
            nav(2, "phone_type_text", selEdit, tabMine, tabMine),
            nav(3, "phone_tap", iconA, tabHome, tabMine),
            nav(4, "phone_tap", iconB, tabHome, tabMine),
        )
        val graph = ScreenMapBuilder().apply("run4", events).getValue(app)
        assertEquals(ScreenGraph.CURRENT_SCHEMA_VERSION, graph.schemaVersion)
        assertEquals("tabs with same skeleton must split", 2, graph.nodes.size)
        val homeNode = graph.nodes.values.first { "Home" in it.selectedAnchors }
        val mineNode = graph.nodes.values.first { "Mine" in it.selectedAnchors }
        assertTrue(homeNode.id != mineNode.id)
        assertEquals(3, homeNode.transitions.size)
        assertEquals(selMine, homeNode.transitions.values.first { it.target == "Mine" }.selector)
        assertEquals(null, mineNode.transitions.values.single().selector)

        assertTrue(!com.wangzan101.mika.core.learn.replay.RouteAnchors.stable("Xiaomi"))
        assertTrue(!com.wangzan101.mika.core.learn.replay.RouteAnchors.stable("Redmi"))
        assertTrue(!com.wangzan101.mika.core.learn.replay.RouteAnchors.stable("Pixel"))
        assertTrue(!com.wangzan101.mika.core.learn.replay.RouteAnchors.stable("Galaxy"))
        assertTrue(!com.wangzan101.mika.core.learn.replay.RouteAnchors.stable("iPhone"))
    }
}
