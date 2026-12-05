# On-device AI real-device QA checklist

Synthetic test data only. Never use real personal notes. Record each item as Pass / Fail / Not run, with device model, OS build and date. Not run is never reported as Pass.

## Preconditions

- Android: AI Lab built with `-PenableAiLab=true` (see `androidAiLab/README.md`), installed beside the normal app; AICore present and up to date.
- iOS: Debug build only (AI adapter and Siri shortcut are `#if DEBUG`). Apple Intelligence-capable iPhone on iOS 26+, Siri language Korean.
- Back up nothing real; seed the normal app with the synthetic notes below.

Synthetic seed notes:

1. `내일 회의때 자료를 준비 해야되요.`
2. `3월 15일 14:30 회의 😀 https://example.com/a 참고 하세요`
3. 12-sentence summary fixture from `KoreanAiFixtures.summarization`
4. `- [ ] 가상 보고서 작성` / `- [x] 완료한 일` (weekly tasks)
5. Emoji and special characters: `👨‍👩‍👧 🇰🇷 ❤️ <b>&amp;</b> %s ${x}`
6. Long note: about 15,000 Korean characters (repeat fixture 3)

## Android (AI Lab, ML Kit GenAI)

| # | Check | Expected |
|---|---|---|
| A1 | Launch on a supported device, tap 확인 for 교정/요약 | READY or NEEDS_MODEL, never a crash |
| A2 | NEEDS_MODEL → 모델 준비 on Wi-Fi | becomes READY; no download without the tap |
| A3 | Proofread seed 1 | Spacing/spelling corrected; meaning unchanged |
| A4 | Proofread seed 2 | Numbers, URL, emoji identical, or result shown as 실행 실패 (validator rejection) |
| A5 | Summarize fixture | No invented names, dates or numbers; schedule items not dropped (manual fact check) |
| A6 | Input over 240 chars (proofread) or under 401 chars (summary) | 입력 제한 초과, no inference |
| A7 | Tap 실행 repeatedly | Buttons disabled while busy; one result |
| A8 | Leave screen/rotate during inference | No crash; stale result not shown on return |
| A9 | Airplane mode after both models READY | Both operations still run |
| A10 | Airplane mode with model not downloaded | NEEDS_MODEL / UNAVAILABLE, app usable |
| A11 | Unsupported device or unlocked bootloader | UNAVAILABLE, no download, no inference |
| A12 | Light and dark mode | Text readable in both |
| A13 | Normal AJ Notes app: save, edit, delete+undo, search, pin, backup export/import | Unchanged behaviour; AI Lab never reads its notes |
| A14 | Weekly tasks screen with seed 4 | Only unchecked items listed; task draft not auto-saved |

Instrumented smoke (optional, explicit opt-in): see `androidAiLab/README.md`.

## iOS (Foundation Models, App Intents)

| # | Check | Expected |
|---|---|---|
| I1 | Capability on Apple Intelligence device, Korean enabled | ready |
| I2 | Apple Intelligence off / model downloading | unavailable / needsModel, no crash |
| I3 | Non-eligible iPhone or iOS < 26 | unavailable; app fully usable |
| I4 | Proofread and summarize seeds 1–3 (debug harness) | Same quality criteria as A3–A5 |
| I5 | Cancel the task during generation | `.cancelled`, nothing applied |
| I6 | Airplane mode with model ready | Generation still succeeds |
| I7 | Siri: "AJ Notes 열어 줘" | App opens after device authentication; no note content read |
| I8 | Shortcuts app shows "Open AJ Notes" | Present in Debug builds only |
| I9 | Locked device + Siri | Authentication required before opening |
| I10 | Existing features: save, edit, delete+undo, search, weekly tasks, backup/restore | Unchanged |
| I11 | Light and dark mode | Readable |

Editor-level checks (apply after review, undo, edit during inference) need the AI UI wired into the production editors, which requires separate UI approval. Until then they are covered only by shared unit tests (`NotesStoreAiFlowTest`, `NotesStoreAiTest`).

## Validator scope and limits

Both adapters (Android `AndroidLocalNoteAi`, iOS `IOSLocalNoteAI`) and the editor session run the same shared `NoteAiResponseValidator`. It rejects, without touching the note:

- Proofreading that changes numbers (sign including attached `-5`/`+5`, decimals, leading zeros), URLs (full path, Hangul included; only attaching the following particle is allowed), emoji grapheme clusters (flags, ZWJ, skin tones, keycaps), task checkboxes or format placeholders (`%s`, `{name}`, `${x}`)
- Proofreading that drops negation (안/않/못/없/아니), moves it to another word, or changes a name before an honorific or a capitalised Latin name
- Summaries with dates, years or times not in the source (no recombination; 오전 12시 = 00:00), numbers not in the source (sign and decimals kept), unknown or swapped people (with an honorific, capitalised, or three-syllable surname + name), 미확정→확정, or negation dropped or moved to another item
- Answers or explanations instead of corrections (length and arrow checks)

These are rule-based heuristics, not semantic verification. Paraphrased distortions, wrong causality, swapped roles, omitted facts, two-syllable given names without an honorific ("민수가") and negation expressed without the usual markers can still pass. Some valid edits are rejected on purpose (for example clause reordering that moves numbers, or correcting a misspelled word right before `님`). Therefore:

- Every result stays a proposal. The original is shown next to it, and the user must explicitly confirm before it is applied.
- Nothing is saved until the normal Save action. Undo restores the exact original before saving.
- Device QA must still check summaries for omissions and distortions manually (A5, I4).

## Data preservation sign-off

- [ ] Original note unchanged on disk until the user taps Save after applying
- [ ] Undo restores the exact original before save
- [ ] Rejected or late AI responses never alter the draft
- [ ] Backup exported before and after AI QA restores identically
- [ ] No network traffic during inference (proxy or airplane-mode check)
