# Assistant golden fixtures — the shared wire contract

**One directory, two readers.** The server's pytest suite
(`test/assistant/unit/test_assistant_cli_and_config.py` and
`test/assistant/integration/`) validates these files against the real FastAPI
endpoints and wire serializers, and the Android `AssistantGoldenFixtureTest`
(`:core:data`) reads the *same files* off its unit-test classpath — a Gradle
`Sync` task stages this directory to `/golden/assistant/<name>.json`. A protocol
change edits one file and both suites see it in the same commit; there is no
second copy to keep in step.

The wire contract's authoritative home is `docs/ARCHITECTURE.md` ("Assistant:
Multi-Turn Interactive Sessions"); the Android DTOs are specified in
`android/specs/assistant.md`.

## Request fixtures (all 6 request DTOs, omitting null optionals)

| File | Endpoint & DTO |
|---|---|
| `create-thread-request.json` | `POST /api/assistant/threads` (`CreateThreadRequestDto`, `sync_note` omitted) |
| `post-message-request.json` | `POST /api/assistant/threads/{id}/messages` (`PostMessageRequestDto`, `action="message"`, `proposal_message_id` omitted) |
| `post-apply-request.json` | `POST /api/assistant/threads/{id}/messages` (`PostMessageRequestDto`, `action="apply"`, `sync_note` and `message` omitted) |
| `stop-turn-request.json` | `POST /api/assistant/threads/{id}/stop` (`StopTurnRequestDto`) |
| `retry-turn-request.json` | `POST /api/assistant/threads/{id}/retry` (`RetryTurnRequestDto`, `sync_note` omitted) |
| `fork-thread-request.json` | `POST /api/assistant/threads/{id}/fork` (`ForkThreadRequestDto`, `action="recover"` with `expected_attempt_id`) |
| `dismiss-proposal-request.json` | `POST /api/assistant/threads/{id}/dismiss-proposal` (`DismissProposalRequestDto`) |

## Response fixtures (all 13 endpoints, omitting absent optionals)

| File | Endpoint & DTO |
|---|---|
| `config-response.json` | `GET /api/assistant/config` (`AssistantConfigDto` — `agy`/`claude` with `default_model`, `codex` omitting `default_model`) |
| `starters-response.json` | `GET /api/assistant/starters` (`List<AssistantStarterDto>` — `icon`/`placeholder` omitted and present) |
| `active-running-response.json` | `GET /api/assistant/active` (`ActiveTurnEnvelopeDto` while a turn is running) |
| `active-idle-response.json` | `GET /api/assistant/active` (`{}` when idle) |
| `attempt-receipt-response.json` | `GET /api/assistant/attempts/{attempt_id}` (`AttemptReceiptDto`) |
| `threads-list-response.json` | `GET /api/assistant/threads` (`List<ThreadSummaryDto>` — `model`, `forked_from_id`, `proposal_message_id` present and omitted) |
| `thread-detail-response.json` | `GET /api/assistant/threads/{id}` (`ThreadDetailDto` — user, completed assistant with open proposal, failed turn, and running turn) |
| `turn-admission-response.json` | `201` shared by `POST /threads`, `/messages`, `/retry`, and `/fork` (`TurnAdmissionResponseDto`) |
| `stop-turn-response.json` | `200` from `POST /api/assistant/threads/{id}/stop` (`StopTurnResponseDto`) |
| `dismiss-proposal-response.json` | `200` from `POST /api/assistant/threads/{id}/dismiss-proposal` (`DismissProposalResponseDto`) |
| `delete-thread-response.json` | `200` from `DELETE /api/assistant/threads/{id}` (`DeleteThreadResponseDto`) |

## Error fixtures (domain envelopes, schema 422 array, and unmounted 404)

| File | HTTP status & shape |
|---|---|
| `error-404-thread-not-found.json` | `404` `error_code="thread_not_found"` |
| `error-404-starter-not-found.json` | `404` `error_code="starter_not_found"` |
| `error-404-attempt-not-found.json` | `404` `error_code="attempt_not_found"` |
| `error-404-unmounted.json` | `404` bare FastAPI `{"detail": "Not Found"}` when `WELLNESS_DISABLED_MODULES=assistant` |
| `error-409-busy.json` | `409` `error_code="busy"` with `active_thread_id` and `active_attempt_id` |
| `error-409-stale-proposal.json` | `409` `error_code="stale_proposal"` |
| `error-409-unresumable-thread.json` | `409` `error_code="unresumable_thread"` |
| `error-409-invalid-retry-state.json` | `409` `error_code="invalid_retry_state"` |
| `error-409-attempt-mismatch.json` | `409` `error_code="attempt_mismatch"` |
| `error-409-stop-in-progress.json` | `409` `error_code="stop_in_progress"` |
| `error-409-request-id-conflict.json` | `409` `error_code="request_id_conflict"` |
| `error-409-thread-active.json` | `409` `error_code="thread_active"` |
| `error-422-validation-error.json` | `422` `error_code="validation_error"` |
| `error-422-schema-array.json` | `422` standard FastAPI validation array (`{"detail": [...]}`) |

## Provenance

Every value is synthetic and was authored directly from the protocol spec — no
live database or personal file was involved. All calendar dates and UTC
timestamps use the far-future `2030-01-*` convention so staged literals can
never collide with real records scanned by `bin/scan_personal_data.py`.
