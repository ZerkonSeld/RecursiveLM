package com.androidharness.app.agent

import android.util.Log
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.data.SessionRepository
import com.androidharness.app.data.SettingsRepository
import com.androidharness.app.workspace.WorkspaceManager
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.data.ProviderRepository
import com.androidharness.app.llm.RequestOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Recursive self-improvement: after a run finishes, the agent reviews its own work,
 * proposes concrete improvements to itself (prompts, skills, config, code), executes
 * them (optionally with subagents), and repeats until a judge says it is done or the
 * round limit is reached.
 *
 * Hooked into [RunManager] after a clean run end. Runs on its own scope so a finished
 * chat keeps improving while the user is elsewhere.
 *
 * The agent's own turns are written into the chat so the work is visible and auditable.
 */
class SelfImprovementManager(
    private val engine: AgentEngine,
    private val sessions: SessionRepository,
    private val settings: SettingsRepository,
    private val providers: ProviderRepository,
    private val workspace: WorkspaceManager,
) {
    private val improving = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private companion object {
        /** Hard cap on one improvement turn so a stuck tool cannot hold the loop forever. */
        const val TURN_TIMEOUT_MS = 10 * 60 * 1000L
    }

    /** Call after a run completes. Starts a background improvement cycle if enabled. */
    fun improveAfterRun(sessionId: String, apiKey: String, config: ProviderConfig, maxContextTokens: Int) {
        if (!improving.add(sessionId)) return // one cycle at a time per session
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO).launch {
            try { runCycle(sessionId, apiKey, config, maxContextTokens) }
            catch (e: Exception) { Log.w("SelfImprovement", "Self-improvement cycle failed", e) }
            finally { improving.remove(sessionId) }
        }
    }

    private suspend fun runCycle(sessionId: String, apiKey: String, config: ProviderConfig, maxContextTokens: Int) {
        val s = settings.settings.first()
        if (!s.selfImprovementEnabled) return
        val maxRounds = s.selfImprovementMaxRounds.coerceIn(1, 20)
        val focus = s.selfImprovementFocus

        for (round in 1..maxRounds) {
            val prior = sessions.messagesLimited(sessionId, 400)
            if (prior.isEmpty()) return
            val turnId = "self-improve-${System.currentTimeMillis()}"
            val kickoff = ChatMessage(role = Role.USER,
                text = SelfImprovementPrompt.kickoff(focus, round, maxRounds))
            // The agent reviews real history, then improves itself.
            val history = prior + kickoff

            val result = runTurn(sessionId, turnId, config, apiKey, maxContextTokens, history)
            if (!result.ok) {
                Log.w("SelfImprovement", "Round $round failed: ${result.error}")
                return
            }

            val verdict = judgeImprovement(sessionId, sessions.messagesLimited(sessionId, 200), config, apiKey, maxContextTokens, round, maxRounds, focus)
            if (!verdict.continueImproving) {
                Log.i("SelfImprovement", "Done after $round round(s): ${verdict.reason}")
                return
            }
        }
        Log.i("SelfImprovement", "Stopped after $maxRounds round(s).")
    }

    private class TurnResult(val ok: Boolean, val error: String? = null)

    /**
     * Runs one agent turn and persists its committed messages. The event flow is
     * consumed directly (no durableEvent), so it also terminates on Finished/Error.
     */
    private suspend fun runTurn(
        sessionId: String,
        turnId: String,
        config: ProviderConfig,
        apiKey: String,
        maxContextTokens: Int,
        history: List<ChatMessage>,
    ): TurnResult = withContext(Dispatchers.IO) {
        var error: String? = null
        sessions.addMessage(sessionId,
            history.last(), turnId) // persist the kickoff so the chat reads in order
        // A headless run uses FULL_AUTO (no approval prompts, sandbox stays on) so it can
        // never stall waiting for a person. The timeout bounds a stuck tool.
        val finished = kotlinx.coroutines.withTimeoutOrNull(TURN_TIMEOUT_MS) {
            engine.run(
                sessionId = sessionId,
                turnId = turnId,
                config = providers.resolveHarnessConfig(config),
                apiKey = apiKey,
                history = history, // prior turns plus the kickoff that carries the review + instructions
                permissionMode = { PermissionMode.FULL_AUTO },
                sessionAllowedTools = mutableSetOf(),
                workspace = workspace.forSession(sessionId),
                options = RequestOptions(maxOutputTokens = 4096, cacheKey = sessionId),
                maxContextTokens = maxContextTokens,
                mode = AgentMode.ACT,
                subagentRuns = null,
                maxIterations = 10,
            ).collect { event ->
                when (event) {
                    is AgentEvent.AssistantCommitted -> sessions.addMessage(sessionId, event.message, turnId)
                    is AgentEvent.ToolMessageCommitted -> sessions.addMessage(sessionId, event.message, turnId)
                    is AgentEvent.Error -> error = event.message
                    else -> Unit
                }
            }
            true
        }
        if (finished == null) return@withContext TurnResult(ok = false, error = "Timed out")
        TurnResult(ok = error == null, error = error)
    }

    /** Ask a fresh model whether the latest self-improvement was genuine and useful. */
    private suspend fun judgeImprovement(
        sessionId: String,
        history: List<ChatMessage>,
        config: ProviderConfig,
        apiKey: String,
        maxContextTokens: Int,
        round: Int,
        maxRounds: Int,
        focus: List<String>,
    ): SelfImprovementVerdict = withContext(Dispatchers.IO) {
        val prompt = buildString {
            append("You are judging whether an agent's self-improvement round was genuine and useful.\n")
            append("Round ").append(round).append(" of ").append(maxRounds).append(".\n")
            if (focus.isNotEmpty()) append("Focus areas: ").append(focus.joinToString(", ")).append('\n')
            append("\nRecent transcript:\n")
            history.takeLast(60).forEach { m ->
                append("\n[").append(m.role.name).append("] ").append(m.text.take(2000))
            }
            append("\n\nDid the agent make a concrete, verifiable improvement to itself ")
            append("(prompts, skills, config, code, workflow)?\n")
            append("Reply with exactly one JSON object and nothing else:\n")
            append("{\"continueImproving\": true|false, \"reason\": \"...\"}\n")
            append("continueImproving = false when the improvement is genuine and complete, or nothing needs improving. ")
            append("continueImproving = true when the last round was incomplete or more work remains.")
        }

        val text = StringBuilder()
        engine.run(
            sessionId = sessionId,
            turnId = "self-improve-judge-$round",
            config = providers.resolveHarnessConfig(config),
            apiKey = apiKey,
            history = listOf(ChatMessage(role = Role.USER, text = prompt)),
            permissionMode = { PermissionMode.FULL_AUTO },
            sessionAllowedTools = mutableSetOf(),
            workspace = workspace.forSession(sessionId),
            options = RequestOptions(maxOutputTokens = 1024, cacheKey = "self-improve-judge"),
            maxContextTokens = maxContextTokens,
            mode = AgentMode.ACT,
            maxIterations = 1,
        ).collect { event -> if (event is AgentEvent.Text) text.append(event.delta) }

        val reply = text.toString()
        val continueImproving = Regex("\"continueImproving\"\\s*:\\s*true", RegexOption.IGNORE_CASE).containsMatchIn(reply) ||
            (reply.contains("continue", ignoreCase = true) && !Regex("\"continueImproving\"\\s*:\\s*false", RegexOption.IGNORE_CASE).containsMatchIn(reply))
        SelfImprovementVerdict(continueImproving = continueImproving, reason = reply.take(500))
    }
}
