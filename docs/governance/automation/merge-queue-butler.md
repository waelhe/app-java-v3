# منظومة الدمج التلقائي — Merge Queue Butler (2026-12-28)

> **تعريف الحاكمية:** هذا المستند يوثّق المنظومة الدائمة لحل مشاكل الدمج تلقائياً بأمر المالك الصريح (2026-12-28): «اريد حل مشاكل الدمج تلقائيا، تحسين النظام ولا مجرد حوكمة او يدويا».
> **التعليمات الحاكمة:** `AGENTS.md` §0/§1 + `docs/governance/defect-knowledge/review-protocol.md` (معيار التحقق) + البروتوكول الدائم للمهندس (المرجعيات الرسمية حصراً، لا حلول يدوية).
> **الملف التنفيذي:** `.github/workflows/merge-queue-butler.yml` + `.ci/merge_queue_butler.py` + التهيئة `.ci/merge_queue_butler.json`.

## 1. المشكلة المقيسة قبل المنظومة

قياس 2026-12-28 (بوابة التشغيل `enable_automerge`):

- آلية الدمج التلقائي الرسمية في GitHub كانت **معطلة على المستودع** (`allow_auto_merge=false`, `allow_update_branch=false` — مقيس من REST API للمستودع) — كل دمجة كانت تتطلب نقراً يدوياً في اللحظة الخضراء.
- **26/26 PR مفتوح** كان متأخراً عن الأساس (`behind_by` بين 3 و8 — مقيس من `compare` لكل PR) — لا آلية لإبقاء الفروع حديثة.
- الفشلات العابرة تحتاج «إعادة تشغيل» يدوية لكل run.
- عنق الحصة التسلسلية لمزوّد المراجعة (نافذة 45–75 دقيقة للجولة، موثقة في سجل 2026-12-12 W10) جعل الانتظار السلبي هو القاعدة.

## 2. المنظومة المبنية (آليات رسمية موثقة حصراً — لا اختراع)

| المشكلة | الآلية الرسمية | المرجع الرسمي |
|---|---|---|
| الدمج يحتاج نقراً يدوياً | **GitHub Auto-merge**: تفعيل الميزة على المستودع ثم `enablePullRequestAutoMerge` (GraphQL) على كل PR — GitHub نفسه يدمج لحظة اكتمال كل الفحوص الإلزامية وحل الخيوط | docs.github.com — "Automatically merging a pull request" |
| الفروع متأخرة عن الأساس | **تحديث فرع الـPR**: `PUT /repos/{owner}/{repo}/pulls/{n}/update-branch` | docs.github.com/rest/pulls/pulls — "Update a pull request branch" |
| فشل عابر يوقف القيمة | **إعادة تشغيل الفحوص الفاشلة**: `POST /actions/runs/{id}/rerun-failed` بسقف محاولات لكل run (الافتراضي 3) | docs.github.com — "Re-running a workflow" |
| البوابة لا تعيد التقييم بعد اكتمال المراجعة على نفس الرأس | **إعادة تشغيل run البوابة المرتبط بنفس الرأس** (العلاج الموثق في سجل 2026-12-26 W16-6) | قياس سجل البوابة نفسه في `coderabbit-gate.yml` |
| مراجعة مفقودة أو متخطاة على رأس (المقياس 2026-12-28: المزود يتخطى المراجعة التلقائية على هذا المستودع OSS — «Review skipped: manual review required») | أمر CodeRabbit الموثق `@coderabbitai review` كتعليق — وهو المطلق الوحيد الفعّال (تاريخ 34 جولة على #860 هو الدليل القائم) | docs.coderabbit.ai — CodeRabbit commands |

**الانضباط الحاكم للدورة (حماية الحصة التسلسلية):** فعل واحد يستهلك مراجعة لكل دورة كحد أقصى، ولا يُنفَّذ إذا كانت أي مراجعة CodeRabbit جارية على أي PR مفتوح، ولا بينما فحوص الـPR نفسه ما زالت تعمل. كل 20 دقيقة (`7,27,47 * * * *`).

**ما لا تفعله المنظومة أبداً (الحظر المطلق):** لا توافق على مراجعات، لا تحل خيوطاً، لا تزوّر check-runs، ولا تدمج شيئاً لم تُشمّره البوابات — وGitHub يفرض ruleset الحماية (22305466) على كل استدعاء دمج من أصله (رفض 403 للغير المؤهل). هذا هو حدودها البنيوي: **أتمتة الانتظار والتحديث وإعادة التشغيل والتقرير؛ القرار التقني يبقى للمقاييس والبوابات.**

## 3. هوية التشغيل (توثيق أمان صريح)

- **الأساس:** `GITHUB_TOKEN` بتخصصات دنيا (`contents:write`, `pull-requests:write`, `actions:write`, `checks:read`). أحداث GITHUB_TOKEN لا تطلق سير عمل (القاعدة الموثقة الرسمية) — في هذا الوضع يوزّع المنظومة سير عمل CI الأربعة مباشرة عبر `workflow_dispatch` (الاستثناء الموثق: GITHUB_TOKEN **يستطيع** إطلاق workflow_dispatch) وتُبلّغ عن فجوة بوابة CodeRabbit Gate للرؤوس المتحركة بدون هوية مستخدم.
- **الكامل (المفعّل):** سر `BUTLER_TOKEN` (PAT بمستخدم المالك) — دفعات تحديث الفروع بهوية مستخدم حقيقية تطلق **السلسلة الطبيعية كاملة**: سير عمل `pull_request` (CI) + `pull_request_target` (البوابة)؛ والمراجعة تُطلب صراحة بأمر `@coderabbitai review` (المزود يتخطى المراجعة التلقائية على هذا المستودع — مقيس 2026-12-28). هذا هو النمط الرسمي الموثق لتشغيل السير عمل من سير عمل (استخدام PAT بدل GITHUB_TOKEN).
- **توصية أمان واجبة:** لا يمكن التحقق من نوع `BUTLER_TOKEN` أو صلاحياته من محتوى المستودع؛ سجل W19 يصفه بأنه PAT كامل النطاق، بينما كانت الصياغة السابقة تقول `repo` فقط. إلى أن يُفحص من إعدادات الحساب، يعامل كاعتماد واسع الصلاحية. توصي GitHub باستخدام Fine-grained PAT محدود إلى هذا المستودع وصلاحيات Contents/Pull requests/Actions الضرورية فقط، أو GitHub App installation token قصير العمر؛ وتدوير أي PAT classic واسع. لا نضع قيمة السر أو أي جزء منه في السجل.

## 4. قائمة الانتظار والاستثناءات الموثقة

- **الأولوية:** `lifo` (الأحدث أولاً) — يطابق أولوية المالك المعتمدة: إصلاحات الإنتاج (أبواب المال F-001..F-006) قبل الأقدم، والوثائق آخراً.
- **`hold` (استراحة حصة المراجعة وتحديث الفروع):** #787 والشرائح #806–#811. هذا الحقل لا يمنع دمج مرشح #787؛ فهو يبقى خاضعاً لبوابة تغطية التجارة الكاملة.
- **`never_merge` (حظر دمج دائم):** #806–#811 شرائح تغطية/تتبع فقط، وليست طلبات تنفيذ؛ لا يجوز دمجها منفردة. يقرأ `CodeRabbit Gate` هذه القائمة من `main` الموثوق ويفشل مغلقاً لهذه الأرقام، بينما يقوم Butler بإلغاء طلبات auto-merge القائمة ومنع إعادة تمكينها أو الدمج المباشر. هذا فصل صريح بين «إيقاف استهلاك حصة المراجعة» و«عدم الدمج مطلقاً».
- **تقرير كل دورة:** جدول $GITHUB_STEP_SUMMARY لكل PR: الحالة، التأخر عن الأساس، الخيوط غير المحلولة، تفعيل auto-merge، الخلية السداسية للفحوص الست، وما يحتاج عمل وكيل صريح (خيوط مفتوحة / تعارضات / مسودة).

## 5. التحقق المستمر

- بقاء `allow_auto_merge=true` و`allow_update_branch=true` على المستودع (قياس REST دوري).
- كل دمجة تمر حصراً عبر البوابات الست + حل الخيوط؛ وCodeRabbit Gate يقرأ قائمة `never_merge` من `main` الموثوق قبل فحص CodeRabbit/الاختبارات، لذلك لا تكفي حالة auto-merge قديمة أو فحوص خضراء لدمج شرائح التتبع.
- GitHub يوثق أن حالات `successful` و`skipped` و`neutral` قد تستوفي required status checks؛ لذلك لا نعتمد على skipped وحده لفرض حظر الأعمال غير المسموح بدمجها، بل نستخدم فشلاً صريحاً في بوابة مطلوبة.
- سجل المراجعة العدائية السلوكية يعيد التحقق المؤرخ لهذه المنظومة في جولاته (أثرها على: W10 عنق الحصة، W16 مأزق البوابة، W9 تسلسل الحملة).


## 6. سياسة عدم الدمج للشرائح

- `.ci/merge_queue_butler.json` يعرّف `never_merge=[806..811]` منفصلة عن `hold`.
- سير عمل `coderabbit-gate.yml` يحمّل ملف السياسة من `main` عبر Contents API؛ إن تعذر تحميله يفشل مغلقاً. إذا كان PR ضمن `never_merge` يعيد الفحص فشلاً صريحاً، وهو أحد الفحوص المطلوبة على `main`.
- Butler يعطّل أي طلب GitHub auto-merge قائم لهذه الأرقام عبر `disablePullRequestAutoMerge`, ولا يفعّلها ولا يدمجها مباشرة ولا يعيدها إلى قائمة المراجعة.
- #787 يبقى مرشح التجارة الوحيد؛ ليس ضمن `never_merge`, لكنه لا يعبر إلا عندما تكتمل بوابة التغطية الكاملة وجميع الشروط الإلزامية.

## 7. اعتماد PAT

GitHub ينصح باستخدام Fine-grained PAT بدلاً من PAT classic متى أمكن؛ يمكن قصره على مستودع واحد واختيار الصلاحيات المطلوبة وانتهاء محدد. ويوصي بتطبيق GitHub App للتكاملات طويلة العمر. لا يقرأ Butler محتوى السر ولا يطبع أي token. تدوير السر الحالي وتحقق نطاقه يتطلبان إجراء المالك في إعدادات الحساب/المستودع، ولا يمكن إثباته من API محتوى المستودع.

## 8. الاختبارات

`.ci/tests/test_merge_queue_butler.py` يثبت أن الشريحة لا تُدمج حتى مع جميع الفحوص الخضراء، وأن #787 يبقى مرشحاً منفصلاً، وأن الخيوط أو الفحوص الناقصة/الجارية أو skipped لا تسمح بالدمج.


**Ordering invariant:** the Butler evaluates permanent `never_merge` policy before Draft/hold short-circuits. A tracking-only PR that becomes Draft while an auto-merge request is already enabled must still have auto-merge disabled.


## 9. Human approval is a required merge invariant

The current GitHub ruleset 22305466 has `required_approving_review_count=0`. GitHub auto-merge only waits for the requirements actually defined by the ruleset. This is insufficient when CodeRabbit auto-review is skipped on this small public OSS repository and the CodeRabbit Gate accepts COMMENTED as a completed review verdict.

The trusted configuration therefore requires at least one **human approval on the exact current PR head**, from a non-author account whose repository association is OWNER, MEMBER, or COLLABORATOR. The CodeRabbit Gate applies this to every PR author type, including Dependabot/GitHub App PRs. The most recent eligible review from each reviewer is used; a later CHANGES_REQUESTED blocks the gate. Bot reviews, PR-author self-approvals, stale-head approvals, COMMENTED and DISMISSED are not approvals.

This condition is enforced in two places after this PR is adopted:
- The trusted `CodeRabbit Gate` reads the required count and trusted associations from `main`, loads the helper from the exact PR base commit, and fails closed if review pagination or policy loading fails. It runs for bot and human PRs; the CodeRabbit bot's lack of a seat is not a human-approval exemption.
- The Butler independently checks the same exact-head human-approval policy before enabling GitHub auto-merge or attempting a direct merge. It disables any already-enabled auto-merge request when the approval is stale/missing, and re-evaluates the review after each new head.

GitHub's settings API confirms the existing ruleset has zero approvals. This PR does **not** mutate repository ruleset settings; changing the ruleset itself remains an explicit owner/admin action. The required check is the fail-closed application-level enforcement until the ruleset is strengthened. A green CodeRabbit COMMENTED review is not a human approval.

Official basis: GitHub documents that auto-merge waits for configured required reviews and status checks, and that COMMENTED is distinct from APPROVED. The zero-approval ruleset therefore does not create a human review requirement by itself.
