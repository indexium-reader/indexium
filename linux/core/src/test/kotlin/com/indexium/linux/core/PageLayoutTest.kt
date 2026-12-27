package com.indexium.linux.core

import kotlin.test.Test
import kotlin.test.assertEquals

class PageLayoutTest {
	private val w = floatArrayOf(100f, 200f, 100f)
	private val h = floatArrayOf(100f, 100f, 300f)
	private val l = PageLayout(w, h, 2f, 10f)

	@Test fun positions() {
		assertEquals(listOf(10f, 220f, 430f), (0..2).map(l::top))
		assertEquals(420f, l.contentWidth)
		assertEquals(1040f, l.contentHeight)
		assertEquals(400f, l.left(0, 1000f))
	}

	@Test fun findsVisiblePages() {
		assertEquals(0..0, l.visible(0f, 100f))
		assertEquals(0..1, l.visible(100f, 200f))
		assertEquals(1..2, l.visible(300f, 5000f))
		assertEquals(0, l.pageAt(-50f))
	}

	@Test fun anchorSurvivesZoom() {
		val a = l.anchorAt(730f)
		assertEquals(PageLayout.Anchor(2, 0.5f), a)
		assertEquals(380f, PageLayout(w, h, 1f, 10f).yOf(a))
	}

	@Test fun facingPagesMeetInTheMiddle() {
		val l = PageLayout(floatArrayOf(100f, 100f, 80f, 100f), floatArrayOf(200f, 200f, 100f, 200f), 1f, 10f, twoPages = true)
		assertEquals(listOf(0, 1, 1, 2), (0..3).map(l::rowOf))
		assertEquals(l.top(1), l.top(2))
		assertEquals(4f, l.left(2, 400f) - (l.left(1, 400f) + l.width(1)))
		assertEquals(l.left(1, 400f), l.left(3, 400f), "a missing page keeps its room")
		assertEquals(1..2, l.visible(l.top(1) + 5, 50f))
		assertEquals(2, l.pageUnder(l.left(2, 400f) + 5, l.top(2) + 5, 400f))
		assertEquals(null, l.pageUnder(l.left(2, 400f) + 5, l.top(2) + 150, 400f))
	}
}
