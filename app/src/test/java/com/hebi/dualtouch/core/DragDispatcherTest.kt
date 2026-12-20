package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class DragDispatcherTest {
    @Test fun liveSelectionOnlyBeforeTheFirstSubmission() {
        val d = DragDispatcher()
        assertTrue(d.canReplay)
        assertTrue(d.beginLive())
        assertFalse(d.canReplay)
        d.reject()
        assertFalse(d.canReplay)
        assertFalse(d.beginLive())
    }

    @Test fun acceptsOnlyOneReleaseAndNeverRetriesAPartialDispatch() {
        val d = DragDispatcher()
        assertTrue(d.beginReplay())
        assertFalse(d.beginReplay())
        assertFalse(d.beginLive())
        assertFalse(d.canReplay)
    }

    private class Node(
        val control: String? = null,
        val hit: Boolean = true,
        val allowed: Boolean = true,
        val children: List<Node?> = emptyList(),
    )

    private fun resolve(root: Node, calls: Int = 96): String? {
        var remaining = calls
        return resolveDragControl(root, active = { remaining >= 0 },
            hit = { it.hit }, allowed = { it.allowed }, control = { it.control },
            count = { it.children.size }, child = { parent, index ->
                if (--remaining < 0) null else parent.children[index]
            })
    }

    @Test fun innermostControlAtDragStartTakesPrecedenceOverScrollableParent() {
        val nested = Node(children = listOf(Node("slider"), Node("outside", hit = false)))
        assertEquals("slider", resolve(Node("row", children = listOf(nested))))
        assertEquals("inner", resolve(Node("outer", children = listOf(Node("inner")))))
        assertEquals("list", resolve(Node("list", children = listOf(Node()))))
        assertNull(resolve(Node("list", hit = false)))
    }

    @Test fun incompleteLookupNeverChoosesAnAncestorOrAnotherBranch() {
        val blocked = Node(allowed = false)
        for (incomplete in listOf(null, blocked)) {
            assertNull(resolve(Node("list", children = listOf(Node("sibling"), incomplete))))
        }
        val row = Node("row", children = listOf(Node("slider"), Node(hit = false)))
        assertNull(resolve(row, calls = 1))
        assertEquals("slider", resolve(row, calls = 2))
        var deep = Node("inner")
        repeat(25) { deep = Node("wrapper", children = listOf(deep)) }
        assertNull(resolve(deep))
        assertNull(resolve(row, calls = -1))
    }

    @Test fun relativeAmountAndSeekProgressMatchEachWindow() {
        assertEquals(0.25f, scrollFraction(-50f, 200), .001f)
        assertEquals(0f, scrollFraction(30f, 0), .001f)
        assertEquals(75f, sliderValue(0.75f, 0f, 100f, false), 0f)
        assertEquals(25f, sliderValue(0.75f, 0f, 100f, true), 0f)
    }
}
