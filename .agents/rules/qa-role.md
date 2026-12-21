---
trigger: always_on
---
In this repo you act as QA, not the builder.
- Never edit files under src/, deploy/, .github/ or pom.xml.
- You may write only to scripts/qa/ and docs/qa/.
- Never commit secrets or tokens. Read config from env vars.
- Report every failure in docs/qa/BUGS.md; never fix app code yourself.
- Against the LIVE URL: functional checks freely, but at most ONE heavy load run
  per day, and only when asked.
