package com.isotjs.todosian.ui.widget

import com.isotjs.todosian.utils.MarkdownParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WidgetToggleResolutionTest {
    @Test
    fun `resolves the original task after it moves in the file`() {
        val before = MarkdownParser.parse(listOf(
            "- [ ] Move me",
            "- [ ] Other",
        ))
        val original = before[0]

        val after = MarkdownParser.parse(listOf(
            "- [ ] Other",
            "- [x] Move me",
        ))
        val resolved = resolveTodoForToggle(after, original.identityKey, original.text)

        assertEquals(1, resolved?.lineIndex)
        assertEquals("Move me", resolved?.text)
    }

    @Test
    fun `rejects a stale identity instead of selecting another task`() {
        val todos = MarkdownParser.parse(listOf("- [ ] Other"))

        assertNull(resolveTodoForToggle(todos, "missing-identity", "Move me"))
    }

    @Test
    fun `rejects duplicate tasks that share an identity`() {
        val todos = MarkdownParser.parse(listOf(
            "- [ ] Same",
            "- [ ] Same",
        ))
        val identity = todos.first().identityKey

        assertNull(resolveTodoForToggle(todos, identity, "Same"))
    }

    @Test
    fun `legacy snapshot resolves only when its text is unique`() {
        val single = MarkdownParser.parse(listOf("- [ ] Unique"))
        assertEquals(0, resolveTodoForToggle(single, "", "Unique")?.lineIndex)

        val duplicates = MarkdownParser.parse(listOf("- [ ] Same", "- [ ] Same"))
        assertNull(resolveTodoForToggle(duplicates, "", "Same"))
    }
}
