# ADR 0010: Any OpenAI-compatible model for AI support (Gemini free tier on the live site)

Status: accepted

## Context
M7 support used Azure OpenAI only. The Azure for Students subscription has no reliable
Azure OpenAI access, and the owner chose Google Gemini's free tier for the live site, accepting
that Google may use free-tier data to improve its products (the support prompts contain only
order status, timestamps and ETAs, no names, addresses or payment details). The free tier allows
roughly 15 requests a minute and a few hundred a day per project, and one support question can
take up to 4 model calls (tool rounds).

## Decision
- `LlmClient` speaks two dialects of the same chat-completions API:
  any OpenAI-compatible endpoint (`LLM_BASE_URL` + `/chat/completions`, `Authorization: Bearer
  LLM_API_KEY`, `model: LLM_MODEL`), preferred when all three are set; otherwise Azure OpenAI
  (`AZURE_OPENAI_*`, unchanged). For Gemini the base URL is
  `https://generativelanguage.googleapis.com/v1beta/openai`.
- Every model call first takes a token from two app-wide Redis counters
  (`LLM_REQUESTS_PER_MINUTE`, default 12; `LLM_REQUESTS_PER_DAY`, default 450), kept under the
  free quota so the app degrades before Google refuses it.
- A 429 pauses all model calls on that instance for the provider's `Retry-After` (default 60 s).
- Over budget, paused, timed out, or any error: the deterministic answer (`source: "rules"`).
  The support endpoint keeps its own per-user rate limit, so one user can't drain the budget.
- The assistant message with `tool_calls` is appended back exactly as received. Gemini 3 returns
  a thought signature with each tool call and rejects the follow-up request without it.

## Consequences
- Switching provider is configuration only; no SDK or new dependency.
- Under heavy load most support answers come from the rules path; that path uses the same tools
  and the same delay classifier, so answers stay correct, just less conversational.
- The budget is shared through Redis, so it holds across instances; the 429 pause is per instance.
