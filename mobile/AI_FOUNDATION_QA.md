# AI foundation validation

This change contains shared editor safety guards and offline weekly tasks. It does not ship an AI model or cloud API.

- Run existing shared Android host tests and Android/iOS validation on the repository's existing standard runners.
- Do not submit to stores or merge until checks pass and device QA is reviewed.
- Keep the account's zero-dollar paid-usage budget unchanged; no larger runners or paid services.
- Android AI Lab and iOS model/Siri experiments remain separate follow-up branches.
- Record actual CI results; source inspection alone is not a passing build.
