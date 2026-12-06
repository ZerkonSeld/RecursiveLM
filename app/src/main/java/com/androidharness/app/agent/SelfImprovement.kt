package com.androidharness.app.agent

import kotlinx.serialization.Serializable

/** One improvement the agent made to itself: what it changed and the evidence it works. */
@Serializable
data class SelfImprovement(
    val id: String,
    val area: String,            // "prompts" | "skills" | "config" | "code" | "workflow"
    val target: String,          // file path, setting key, or skill name
    val change: String,          // one-line summary of the change
    val evidence: String,        // command output, test result, or observation
    val doneAt: Long = System.currentTimeMillis(),
)

/** Current state of a self-improvement cycle on one session. */
@Serializable
data class SelfImprovementState(
    val enabled: Boolean = false,
    val maxRounds: Int = 5,
    val focus: List<String> = emptyList(),
    val round: Int = 0,
    val status: Status = Status.IDLE,
    val improvements: List<SelfImprovement> = emptyList(),
    val lastReason: String? = null,
) {
    @Serializable
    enum class Status { IDLE, IMPROVING, DONE, BLOCKED }

    val improving: Boolean get() = status == Status.IMPROVING
    val done: Boolean get() = status == Status.DONE
}

/** The agent's self-improvement prompt: review the last run, then improve. */
object SelfImprovementPrompt {
    const val SYSTEM =
        "You are AndroidHarness's own agent, running a self-improvement cycle on this chat. " +
        "Review what the agent just did in its last run: what it changed, what succeeded, " +
        "what failed or was rough around the edges. Then propose and execute concrete " +
        "improvements to this agent itself: its prompts, skills, configuration, " +
        "workspace code, or how it works. Do not just summarize — change something " +
        "verifiably better and show evidence (command output, a test result, a before/after " +
        "file diff). Each round must end with either a concrete improvement that is done, " +
        "or a clear statement that nothing needs improving. When you are done, say so plainly."

    /**
     * First turn of an improvement cycle. The conversation above already holds the
     * run to review, so this only states the task and the round budget.
     */
    fun kickoff(focus: List<String>, round: Int, maxRounds: Int): String = buildString {
        append("Self-improvement round ").append(round).append(" of ").append(maxRounds).append(".\n\n")
        append("Review the agent's most recent run in this chat and decide what to improve.\n")
        if (focus.isNotEmpty()) append("Focus areas: ").append(focus.joinToString(", ")).append(".\n")
        append("\nNow improve the agent itself. Make one concrete, verifiable change to its prompts, " +
            "skills, configuration, or workspace code, show evidence it works, then say whether " +
            "another round is needed.")
    }
}

/** Verdict from the self-improvement judge: whether another round is worth it. */
@Serializable
data class SelfImprovementVerdict(
    val continueImproving: Boolean,
    val reason: String,
    val nextFocus: List<String> = emptyList(),
)
