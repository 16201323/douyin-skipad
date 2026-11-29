# Douyin 38.8 Layout Adaptation Implementation Plan

> Execution: implement inline in this session using red–green–refactor; user has approved implementation and device verification.

**Goal:** Recognize the captured Douyin 38.8 promotional card without treating ordinary free drama content as advertising.

**Architecture:** Extend existing focused node queries and evidence evaluation. Isolate verified card ancestry/geometry checks in `PromotionCardTemplate.kt`; keep execution and confirmation in the existing `AdSkipGate`/service pipeline.

**Tech Stack:** Kotlin, AccessibilityNodeInfo, Robolectric/JUnit, Android SDK 34, Gradle 8.7, JDK 17.

## Task 1: Reproduce with node fixtures

- [x] Add `app/src/test/java/com/example/skipad/Douyin388LayoutTest.kt`. Build a 1080×2392 root with same-window `viewpager`, top-left `返回并退出`, bottom `短剧 · 示例剧名`, and nested `2f/q3m` promotion card with a lower-left CTA described as `免费观看` below a `提交,按钮,变暗,不可点击` parent. Assert focused and full inspection produce MEDIUM advertisement evidence and stable rule identity.
- [x] Cover scaled/offset frames, content descriptions, ordinary content, missing exit/footer/pager/container/CTA, excluded panels, hidden/wrong-package/window nodes, disabled/deleted rules, and unknown card structure.
- [x] Add upgrade tests alongside the layout fixture in `Douyin388LayoutTest.kt`: append one new built-in to legacy saved rules, preserve edits/off states, never reinsert after deletion, respect 24-rule limit, reset restores defaults. Existing `EditableRulesTest.kt` remains part of regression verification.
- [x] Run `gradle :app:testDebugUnitTest --tests '*Douyin388LayoutTest' --tests '*EditableRulesTest'`; require assertion failures due to absent adaptation, then implement.

## Task 2: Evidence and template

- [x] Add `RuleEvidence.PROMOTION` and built-in `builtin_promotion_card`, pattern `免费观看`. Include it in exact-label decoration normalization and existing editor enum picker.
- [x] Add bounded template checks for `q3m` inside `2f` inside a visible scrollable `viewpager`, all nodes matching package/window; CTA, submit control and card geometry must match the observed nested layout. Unknown IDs fail closed; no brand checks.
- [x] In `AdDetector.kt` query `返回并退出` and relevant panel labels, inspect its verified pager ancestry and geometry plus footer before accepting the generic exit alias. Read CTA text/description, invoke the template for PROMOTION rules, return MEDIUM only with the complete combination. Include boolean diagnostics, no page text.
- [x] Keep existing media execution, 300ms confirmation, stale-result invalidation and deduplication. Verify by feeding new observations to `AdSkipGate` in regression tests.

## Task 3: Migration and release build

- [x] Migrate legacy persisted lists once using a stored migration marker; append only the new built-in when missing and capacity permits. `save` marks migration handled, preventing future resurrection of deleted rules. Preserve corrupt-storage fallback behavior.
- [x] Run targeted tests until green, then `:app:testDebugUnitTest :app:lintDebug :app:assembleRelease`. Fix only related failures.
- [x] Increment to 1.5.7 / versionCode 19 and document support boundaries in README.

## Task 4: Device verification

- [x] Verify release signing matches installed 1.5.6 before `adb install -r`; keep configuration and permissions.
- [x] Open helper once to resume authorized automatic detection if necessary, return to existing Douyin player, inspect tagged logs and screen/node transitions.
- [x] Confirm current card recognition and actual removal separately. Observe subsequent normal content for repeated skips. Do not press promotion CTA or publish a public Release.
- [x] Clean temporary device/local diagnostic captures and record actual test results and limits in the spec or a diagnostic note.
