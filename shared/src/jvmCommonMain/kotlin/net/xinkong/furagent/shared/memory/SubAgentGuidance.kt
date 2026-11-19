package net.xinkong.furagent.shared.memory

/**
 * Shared sub-agent collaboration protocol for both agents.
 *
 * Kept in one place on purpose: three near-identical copies used to drift
 * (one said "spawn by default", another said "only broad exploration"),
 * which made the model hesitate or misuse sub-agents. The text is English
 * because it is an instruction sent to the model, not user-facing UI.
 */
object SubAgentGuidance {
    const val PROMPT = """[Sub-agents]
run_sub_session is asynchronous: it returns immediately with a line starting "SUB_SESSION:<id>". Give every agent a meaningful title so the user can recognize it, and use expect to specify the exact return format.
Spawn a sub-agent when:
1 Broad exploration across unknown files/directories, or evidence that would flood your context.
2 The question needs more than 5 consecutive tool calls to answer (e.g. "why did the build fail").
3 A self-contained piece of work can run in parallel with other work.
Do NOT spawn a sub-agent when:
- The paths are already known: issue parallel read_file calls in one message instead (sub-agents have startup cost).
- The task depends on the current conversation history, or on editing code you must verify yourself.
- It needs back-and-forth confirmation with the user.
Workflow: dispatch independent sub-agents in the same message so they run in parallel. Continue useful work while they run. When you need their output, call wait_sub_agents(ids=...) instead of sleep or repeated sub_session(op=status) polling. After it returns, call sub_session(op=result, id=...) for each finished agent and merge the conclusions yourself. If wait times out, collect the finished results first and wait again only if still necessary. Always check the status field in a result (running / done / failed / cancelled); never treat a failed or cancelled sub-agent as successful. To continue the same agent with its history, call run_sub_session(session_id=<id>, task=<follow-up>). Stop a stale agent with sub_session(op=stop, id=...). Keep concurrency reasonable."""
}
