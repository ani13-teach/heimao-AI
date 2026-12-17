package me.rerere.rikkahub.data.ai.transformers

import org.junit.Assert.*
import org.junit.Test

class WorkspaceReminderTransformerTest {
    @Test fun `identical instructions appear once with every source path`() {
        val body = "Use the existing files.\nKeep user data.\n"
        val paths = listOf("/root/.agents/AGENTS.md", "/workspace/AGENTS.md", "/workspace/task/AGENTS.md")
        val prompt = buildWorkspaceInstructionsPrompt(paths.map { it to body })
        assertEquals(1, Regex(Regex.escape(body)).findAll(prompt).count())
        paths.forEach { assertTrue(prompt.contains("AGENTS.md source: $it")) }
        assertEquals(prompt, buildWorkspaceInstructionsPrompt(paths.map { it to body }))
    }

    @Test fun `repeated content keeps its last position after different instructions`() {
        val shared = "Use shared rules."
        val specific = "Use directory rules."
        val prompt = buildWorkspaceInstructionsPrompt(listOf(
            "/root/.agents/AGENTS.md" to shared,
            "/workspace/AGENTS.md" to specific,
            "/workspace/task/AGENTS.md" to shared,
        ))
        assertTrue(prompt.indexOf(specific) < prompt.indexOf(shared))
        assertEquals(1, Regex(Regex.escape(shared)).findAll(prompt).count())
        assertTrue(prompt.contains("/root/.agents/AGENTS.md"))
        assertTrue(prompt.contains("/workspace/task/AGENTS.md"))
    }

    @Test fun `different whitespace is preserved and unique sources retain the original format`() {
        val instructions = listOf("/workspace/AGENTS.md" to "Rule.", "/workspace/task/AGENTS.md" to "Rule.\n")
        val prompt = buildWorkspaceInstructionsPrompt(instructions)
        assertEquals("\n\n<workspace_instructions>\nFollow the AGENTS.md instructions below.\n\n" +
            "AGENTS.md source: /workspace/AGENTS.md\nRule.\n\n" +
            "AGENTS.md source: /workspace/task/AGENTS.md\nRule.\n\n</workspace_instructions>", prompt)
        assertEquals("", buildWorkspaceInstructionsPrompt(emptyList()))
        assertEquals("", buildWorkspaceInstructionsPrompt(listOf("/workspace/AGENTS.md" to " \n")))
    }
}
