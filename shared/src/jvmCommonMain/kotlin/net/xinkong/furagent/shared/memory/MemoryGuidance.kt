package net.xinkong.furagent.shared.memory

/**
 * 注入两端 system prompt 的「记忆与知识」行为指引。
 *
 * 为什么抽到 shared：
 *   原先移动端和桌面端各写一段【记忆】，内容只有一行且已经过时——
 *   它说「取用 memory(op=recall)」，但真正的统一入口是常驻的 kb_search；
 *   它也没提注入模式和冲突优先级。两端手抄必然再次分叉，所以放这里共用。
 *
 * 这段话解决三件事：
 *   1. 告诉模型**去哪查**（kb_search 而非只翻 memory.json）；
 *   2. 告诉模型**怎么存**（模式选择，让它主动省 token）；
 *   3. 给出**冲突裁决顺序**——现在有多层记忆同时注入，
 *      没有全局优先级时，模型会在「[偏好] 说优先级最高」和
 *      「画像说以最新说法为准」之间摇摆。
 */
object MemoryGuidance {

    const val PROMPT = """[Memory & Knowledge]
Save: names, occupations, preferences, dislikes, frequently used paths that the user actively reveals, and facts they explicitly corrected — do not wait for the user to say "remember this".
  - Identity/preferences/taboos that hold across contexts → full injection (default), present every turn.
  - Project notes, work diary, one-off conclusions → query-only (inject_mode=query), do not consume per-turn tokens.
  - Things the user mentioned casually, or explicitly said "don't remember this" → do not save.
Retrieve: when answering "what was it like before / where did we leave off / what agreements exist", prefer kb_search — it searches long-term memory, work diary, imported documents, and known execution paths in one pass.
  memory(op=recall) is only for precise per-ID management of a single memory; do not use it as a replacement for search.
Conflict resolution order: user's explicit statement this turn > [偏好] > stable profile > current project context > memory/diary/documents > known execution paths.
  All derived layers (profile, memory map, project context, known paths) are references, not the user's own words; when unsure, use kb_search to fetch the original text and verify.
Governance (when the user asks to organize/clean memories or the knowledge base): this is a one-off restructuring task — follow the flow below and **use parallel tool calls in batches, never delete one by one serially**:
  1. memory(op=list) to fetch everything at once; judge each item and categorize: ① zero-information conversation summaries (only keyword piles / guesses / truncated / duplicate of diary) → delete; ② duplicate content → merge into one (keeping all facts) then delete the old; ③ has facts but missing follow-up conclusion → supplement via save; ④ stable identity/preference profile → keep.
  2. When deleting multiple, issue multiple memory(op=delete, memory_id=...) in the same parallel tool-call block — do not delete one and wait for it.
  3. Technical pitfall knowledge (project details, tool usage, a debugging conclusion) → save(inject_mode=query), not always, to save per-turn tokens; only the stable profile stays always.
  4. Set inject_mode at save time; do not save then set_mode (set_mode on an item already at the target mode replies "no change needed", not a failure).
  5. After governance, give a structured report: what was deleted (with reasons), which groups were merged, what was supplemented, how inject modes were adjusted, and how many open questions remain."""
}
