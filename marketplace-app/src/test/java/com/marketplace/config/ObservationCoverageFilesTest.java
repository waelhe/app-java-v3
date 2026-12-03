package com.marketplace.config;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gate test for the observation-coverage layer: it pins the complete inventory
 * of {@code @Observed} business observations plus the two framework switches
 * that make them live. Same class of latent "config that lies" defect as
 * {@code PlatformGovernanceFilesTest}: nothing at runtime rejects a service
 * command that silently loses its observation — the metrics exporter just
 * stops showing it — only a pinned test keeps the coverage honest.
 *
 * <p>Framework channel (verified from the official bits):
 * {@code ObservationAutoConfiguration$ObservedAspectConfiguration} in
 * spring-boot-micrometer-observation registers the {@code ObservedAspect}
 * when BOTH hold —
 * <ul>
 *   <li>{@code management.observations.annotations.enabled=true} (Boot
 *       reference, Observability: "To enable scanning of observability
 *       annotations like @Observed … set the property to true")</li>
 *   <li>{@code org.aspectj:aspectjweaver} on the classpath ("A dependency on
 *       org.aspectj:aspectjweaver, which is part of
 *       spring-boot-starter-aspectj, is also required") — present via
 *       marketplace-platform-infra</li>
 * </ul>
 *
 * <p>Inventory policy — <b>business commands are observed, reads are not</b>:
 * HTTP-level latency of read endpoints is already measured by the framework's
 * own {@code http.server.requests} observation; a service-level @Observed on
 * the same path would double-count. That is why {@code search} (a read-only
 * projection module) has no entries, while every module that mutates business
 * state does. The exact pinned inventory:
 * <ul>
 *   <li>availability — timeoff.create</li>
 *   <li>booking — create, confirm, complete, cancel, auto.cancel</li>
 *   <li>catalog — create.listing</li>
 *   <li>community — membership.join, membership.leave (L41 — the
 *       neighborhood membership anchor's two commands; the read stays
 *       unobserved per policy); membership.verification.request,
 *       membership.verification.review, membership.verification.queue
 *       (the verification lifecycle's own three command points — the
 *       member's request, the administrative review, and the queue read
 *       the review rides: a queue read that feeds an administrative
 *       decision surface carries its own observation, the moderation
 *       queue's documented exception family); post.create, post.comment, post.delete
 *       (L42 — the feed layer's three commands; the reads stay
 *       unobserved per the same policy); report.create, report.resolve
 *       (L45 — the moderation layer's two commands: a member's report
 *       and the administrative resolve; the queue read stays
 *       unobserved per the same policy); post.react, post.unreact
 *       (L47 — the reactions layer's two commands, the ONE toggle's two
 *       directions; the feed's count/voice reads stay unobserved per
 *       the same policy)</li>
 *   <li>disputes — open, resolve; orders' fulfillment reconciliation
 *       (row 16's DeliveryLegTerminatedEvent edge — order.fulfill.delivery
 *       + order.fulfill.delivery.reconcile, the aggregate's own two
 *       completion commands)</li>
 *   <li>identity — sync.oidc, role.update, role.primary-change (row 26's
 *       atomic primary-role switch — the RoleAssignmentService seam);
 *       follow.create, follow.delete
 *       (W4 — the provider-follow pair's two commands, the one toggle's
 *       two directions; the /me list read and the activation bridge's
 *       fan-out stay unobserved per policy — the bridge runs inside the
 *       registry listener's own unit, not a proxied business entry)</li>
 *   <li>ledger — credit.payment, debit.commission, debit.refund (money
 *       movement; the refund debit mirrors the credit — L24); debit.ads
 *       (W5 — the ad bill's debit: the frozen window charge that consumes
 *       the campaign's budget, a money movement like its siblings)</li>
 *   <li>media — upload.request, upload.confirm, asset.delete (layer 8 — the
 *       presigned media channel; commands per policy, reads via
 *       http.server.requests); media.review.upload.request,
 *       media.review.upload.confirm, media.review.asset.delete (W1 — the
 *       review-photo channel on the same rules, one command surface per
 *       action; the real observation names as declared on the service, not
 *       the shortened form — CodeRabbit W1 r2); upload.request.post (L48 —
 *       the SAME channel's post-targeted declare, its own command point:
 *       the member flow's author gate and per-post position lock are its
 *       own work, measured apart from the provider flow's)</li> *   <li>messaging — send</li>
 *   <li>jobs — create, close, application.create, application.move,
 *       application.withdraw (B-12 — the employment vertical's five
 *       commands, the reviews-pattern module)</li>
 *   <li>notifications — delete, mark.all.read, mark.read, preferences.update
 *       (delete + mark.all.read are B-07's feed pair; preferences.update is L22 —
 *       the per-channel unsubscribe switch write)</li>
 *   <li>payments — process, confirm, cancel; psp.create + psp.webhook
 *       (layer 9 — the real PSP channel; the webhook observation lives on
 *       the Stripe entry point, not the shared dispatch helper, so the
 *       legacy HMAC channel keeps its exact legacy behavior)</li>
 *   <li>pricing — calculate (+ calculate.window — the L26 day-sliced
 *       quote engine, the same read exception as the flat quote),
 *       rule.create, rule.activate, rule.deactivate, rule.delete;
 *       calendar.weekend.upsert, calendar.weekend.delete,
 *       calendar.seasonal.create, calendar.seasonal.update,
 *       calendar.seasonal.delete (L26 — the host's price-calendar commands;
 *       the calendar READ stays unobserved per policy)</li>
 *   <li>provider — create, update, verify, suspend; team.add, team.list,
 *       team.revoke (W5b — the delegation surface's three commands; the
 *       roster read rides the owner's decision surface, the documented
 *       queue-read exception family); rating.stats (L21 — the
 *       event-driven stored-rating recompute; the reads stay unobserved)</li>
 *   <li>reviews — create, update, create.reverse, reply (I8 + L21);
 *       create.organic, moderate.approve, moderate.reject, moderate.hide,
 *       vote, vote.remove (W1 §4.5 — the organic path's commands and the
 *       moderation outcomes; the moderation queue READ stays unobserved
 *       per the same policy)</li>
 *   <li>shared infra — email.send (the open MAIL-provider gate: whatever the
 *       provider decision, delivery latency and outcome become visible)</li>
 * </ul>
 *
 * <p>File-location note: surefire runs with the module basedir
 * ({@code marketplace-app}) as working directory, so the repo root resolves
 * to {@code ../}; running from the repo root is handled by the fallback.
 */
class ObservationCoverageFilesTest {

    private static final Pattern OBSERVED = Pattern.compile(
            "@Observed\\s*\\(\\s*name\\s*=\\s*\"([^\"]+)\"\\s*\\)");

    /** module (from path segment) -> sorted observation names. */
    private static final Map<String, List<String>> EXPECTED = Map.ofEntries(
            Map.entry("marketplace-availability", List.of("availability.timeoff.create")),
            Map.entry("marketplace-booking", List.of(
                    "booking.auto.cancel", "booking.cancel", "booking.complete",
                    "booking.confirm", "booking.create")),
            Map.entry("marketplace-catalog", List.of(
                    // C1 (the typed catalog wave): the attribute dictionary's
                    // four commands — definitions and options are business
                    // writes; every dictionary read stays unobserved per policy.
                    "catalog.attribute-definition.register",
                    "catalog.attribute-definition.update",
                    "catalog.attribute-option.register",
                    "catalog.attribute-option.remove",
                    "catalog.category-attributes.register",
                    "catalog.category-attributes.remove",
                    "catalog.category-attributes.update",
                    "catalog.create.listing",
                    // W3 (G19): the favorites surface's two commands — the
                    // same commands-not-reads policy as every house entry.
                    "catalog.favorites.save", "catalog.favorites.unsave",
                    // C1 (the typed catalog wave): the product-type dictionary
                    // and its assignments — five business commands, the same
                    // commands-not-reads policy; the configuration reads stay
                    // unobserved.
                    "catalog.product-type-attribute.assign",
                    "catalog.product-type-attribute.remove",
                    "catalog.product-type.register",
                    "catalog.product-type.remove",
                    "catalog.product-type.update",
                    // A-17 (C.7 — the M1 store root): the registration command;
                    // the owner read stays unobserved (the commands-not-reads policy).
                    // B-16 (C.8 — the M2 store wave) adds the Q&A pair's two
                    // commands — the same commands-not-reads policy; the wave's
                    // two public reads stay unobserved.
                    "catalog.product.answer.publish", "catalog.product.question.ask",
                    "catalog.product.register",
                    // A-17/C.7 closing increment (PR #673): the store-categories
                    // dictionary's data-operation surface — three business
                    // commands; the configuration read stays unobserved per
                    // the same commands-not-reads policy.
                    "catalog.store-category.register",
                    "catalog.store-category.remove",
                    "catalog.store-category.update",
                    // ADR-0012 (the Saleor plan's Phase 2): the variant's
                    // registration — the Product root's own exact treatment
                    // (registration observed; the inventory and lifecycle
                    // writes and every read stay unobserved per policy).
                    "catalog.variant.register")),
            Map.entry("marketplace-community", List.of(
                    "community.event.create", "community.event.delete",
                    "community.event.rsvp", "community.event.unrsvp",
                    "community.group.join", "community.group.leave",
                    "community.market.create", "community.market.delete",
                    // W6 (J06 — the used-goods journey's own close): the
                    // seller's mark-sold command.
                    "community.market.markSold",
                    "community.membership.join", "community.membership.leave",
                    "community.membership.verification.queue",
                    "community.membership.verification.request",
                    "community.membership.verification.review",
                    "community.poll.create", "community.poll.vote", "community.poll.withdraw",
                    "community.post.comment", "community.post.create", "community.post.delete",
                    // waves D1-D4 (JT-20): the owner's lost&found lifecycle
                    // resolution command (ACTIVE -> RESOLVED/FOUND).
                    "community.post.lostFoundState",
                    "community.post.react", "community.post.unreact",
                    // B-19 (compliance plan C.11): the automatic moderation
                    // rules' operator commands — register/revise/toggle/retire.
                    // The engine's own evaluation rides the creation command's
                    // span (community.report.create) exactly as the human
                    // resolve's hide rides community.report.resolve: the
                    // commands-not-reads policy, the automatic action a side
                    // effect of the report's creation.
                    "community.report.create", "community.report.resolve",
                    "community.rule.register", "community.rule.retire",
                    "community.rule.toggle", "community.rule.update")),
            // ADR-0009: the loan-dispute seam is its own observed command —
            // the freeze path's write (the commands-not-reads policy holds).
            Map.entry("marketplace-delivery", List.of(
                    // scan-sorted alphabetically — the pin must match the
                    // scan's order exactly. V224 (the checkout fulfillment
                    // wave): order.leg.create/split — the confirmation edge's
                    // leg from the frozen selection and the operator's
                    // multi-leg split, the commands-not-reads discipline.
                    // V229 (the operations layer, 603 Phase 4): courier
                    // suspend/reactivate (the operator's lifecycle commands)
                    // plus two documented exceptions to reads-stay-out, both
                    // riding established pin precedents: the dispatch board's
                    // queue snapshot feeds the dispatcher's claim decisions —
                    // an administrative decision surface, the moderation
                    // queue's documented exception family; and the settlement
                    // reconciliation window is a heavyweight per-currency
                    // computation like pricing.calculate.window (the pinned
                    // L26 day-sliced precedent). The queue page read and the
                    // couriers/carriers list reads stay unobserved.
                    "delivery.courier.availability",
                    "delivery.courier.reactivate",
                    "delivery.courier.suspend",
                    "delivery.dispatch.claim",
                    "delivery.dispatch.queues",
                    "delivery.dispatch.sweep",
                    "delivery.job.transition",
                    "delivery.order.leg.create",
                    "delivery.order.leg.split",
                    "delivery.order.quote.create",
                    "delivery.payment.settle",
                    "delivery.quote.create",
                    "delivery.reconciliation.window",
                    "delivery.request.cancel",
                    "delivery.request.create")),
            Map.entry("marketplace-disputes", List.of("dispute.open", "dispute.open.loan", "dispute.resolve")),
            // phase 1 (D-03 + §6.5): the role-assignment and trust
            // -attestation commands join under the same discipline —
            // every business command observed at its service seam,
            // reads stay out (the commands-not-reads policy).
            Map.entry("marketplace-identity", List.of(
                    "email.verification.complete", "email.verification.resend", "email.verification.send",
                    // waves D1-D4: the generalized follows (USER/GROUP) ride
                    // the same observation discipline as the provider follow pair.
                    "follow.group.create", "follow.group.delete",
                    "follow.user.create", "follow.user.delete",
                    "identity.attestation.grant", "identity.attestation.reject",
                    "identity.attestation.request", "identity.attestation.revoke",
                    "identity.role.grant", "identity.role.primary-change", "identity.role.revoke",
                    "password.reset.complete", "password.reset.request",
                    "provider.follow.create", "provider.follow.delete",
                    "user.audit.purge", "user.content.purge", "user.pseudonymize",
                    "user.role.update", "user.self.deletion", "user.status.update",
                    "user.sync.oidc")),
            // B-13 (compliance plan C.3): the institution registry's three
            // business commands (register + the verification request + the
            // review verdict) — the module is not yet in the app reactor
            // (CR-7's wiring rows), but this guard scans the source tree:
            // the pin carries the commands from the day they exist.
            Map.entry("marketplace-institutions", List.of(
                    "institution.register", "institution.verification.request",
                    "institution.verification.review",
                    // waves D1-D4 (CMP-46/JT-10): the delegated urgent-alert
                    // surface — source lifecycle (create + verification
                    // request/review) and the publish/withdraw pair; the
                    // eligibility gates themselves are reads, not commands.
                    "urgentAlert.publish", "urgentAlert.source.create",
                    "urgentAlert.source.verification.request",
                    "urgentAlert.source.verification.review", "urgentAlert.withdraw")),
            // B-14 (compliance plan C.4): the knowledge guide's three
            // business commands (the contribution + the revision + the
            // withdrawal) — the same source-tree-scan discipline.
            Map.entry("marketplace-knowledge", List.of(
                    "knowledge.entry.create", "knowledge.entry.update",
                    "knowledge.entry.withdraw")),
            // B-15 (compliance plan C.5): the console's business commands
            // (the flag/config/geo-setting registrations + updates) — the
            // reads (view/flags/metrics/audit/effective) carry no
            // observation by the commands-not-reads policy. B-18 (C.10)
            // adds the geographic setting pair; the console-operations
            // wave adds the WEB geographic flip (the flag flip's own
            // shape at one scope — the row's state inverted in one call).
            Map.entry("marketplace-console", List.of(
                    "console.config.register", "console.config.update",
                    "console.flag.flip", "console.flag.register", "console.flag.update",
                    "console.geo.setting.flip", "console.geo.setting.register",
                    "console.geo.setting.update")),
            Map.entry("marketplace-jobs", List.of(
                    "job.application.create", "job.application.move",
                    "job.application.withdraw", "job.close", "job.create")),
            Map.entry("marketplace-ledger", List.of(
                    "ledger.credit.commission_reversal", "ledger.credit.payment", "ledger.debit.ads", "ledger.debit.commission", "ledger.debit.refund", "ledger.delivery.payment.capture", "ledger.delivery.payment.refund", "ledger.delivery.revenue.recognize")),
            // ADR-0009 (stage 8): the lending workflow's four commands —
            // offer.publish is the owner's terms write, request/approve/cancel
            // are the loan machine's gates (alphabetical — the scan's order).
            Map.entry("marketplace-lending", List.of(
                    "lending.loan.approve", "lending.loan.cancel",
                    "lending.loan.request", "lending.offer.publish")),
            Map.entry("marketplace-media", List.of(
                    "media.asset.delete", "media.review.asset.delete",
                    "media.review.upload.confirm", "media.review.upload.request",
                    "media.thumbnail.process", "media.upload.confirm",
                    "media.upload.request", "media.upload.request.post")),            Map.entry("marketplace-messaging", List.of("messaging.send")),
            Map.entry("marketplace-orders", List.of(
                    // A-11 (compliance plan wave C: C.1) — the order machine's
                    // four commands (the reads stay unobserved per the
                    // commands-not-reads policy).
                    // ADR-0010: the multi-seller split's intent creation is its
                    // own observed command (order.payment-intent rides the
                    // per-seller place loop — alphabetical, the scan's order).
                    // PR #607 (Saleor plan phase 1, A-17): the merchant order
                    // surface's three command wrappers — each seller command
                    // is its own business entry that gates on the same machine
                    // edge; the seller reads (sales page, seller order detail)
                    // stay unobserved per the same commands-not-reads policy.
                    // PR #604 (the delivery vertical slice): the three
                    // delivery-linking commands on the order surface — the
                    // attach/clear pair for the shipment link and the
                    // delivery-driven fulfillment edge. Alphabetical: the
                    // scan sorts and the pin must match it exactly.
                    // F-002 (the CodeRabbit review's TOCTOU Major): the
                    // unpaid-order sweep's own cancellation edge — the
                    // machine's cancel guards PLUS the locked money re-read,
                    // a business command distinct from the buyer/admin cancel.
                    "order.cancel", "order.cancel-unpaid-sweep", "order.confirm",
                    "order.delivery.attach", "order.delivery.clear",
                    "order.fulfill", "order.fulfill.delivery", "order.fulfill.delivery.reconcile",
                    "order.payment-intent", "order.place",
                    // V230 (the RMA lifecycle): the return/exchange edges' six
                    // commands — the buyer's request/cancel, the operational
                    // approve/reject/receive, and the terminal complete
                    // (the refund itself rides the payments module's own
                    // observed refund path; the reads stay unobserved per
                    // the commands-not-reads policy).
                    "order.return.approve", "order.return.cancel",
                    "order.return.complete", "order.return.receive",
                    "order.return.reject", "order.return.request",
                    "order.seller.cancel", "order.seller.confirm",
                    "order.seller.fulfill")),
            Map.entry("marketplace-notifications", List.of(
                    "notification.delete", "notification.mark.all.read",
                    "notification.mark.read",
                    // phase 7 (§8.1): the routing wave's preference-surface
                    // commands join under the same discipline — the topic
                    // hierarchy update and the geo subscribe/withdraw pair.
                    "notification.preferences.geo.subscribe",
                    "notification.preferences.geo.withdraw",
                    "notification.preferences.topics.update",
                    "notification.preferences.update")),

            Map.entry("marketplace-payments", List.of(
                    // Row 15 (part 4, agent findings 2026-10-26T11:43): the
                    // abandonment layer's two commands — the capture-refund
                    // edge (`payment.abandonment.refund`, the intent's own
                    // frozen-scope refund) and the terminal resolution
                    // (`payment.abandonment.resolve`, the settlement's
                    // canceled/expired answer). Both are business writes at
                    // their own service seam; the recovery sweep's reads stay
                    // unobserved per the commands-not-reads policy.
                    "payment.abandonment.refund", "payment.abandonment.resolve",
                    "payment.cancel", "payment.confirm", "payment.delivery-intent.create", "payment.delivery.refund", "payment.fail", "payment.process",
                    "payment.psp.create", "payment.psp.refund", "payment.psp.webhook",
                    // W11 (the matrix's G5): the settlement-eligibility READ —
                    // the administrative-decision-surface exception family
                    // (the verification-queue and dispatch-board precedents):
                    // the finance operator's payout-preparation read carries
                    // its own observation; plain reads stay unobserved per
                    // the commands-not-reads policy.
                    "payments.settlement.eligibility")),
            Map.entry("marketplace-pricing", List.of(
                    "pricing.calculate", "pricing.calculate.window",
                    "pricing.calendar.seasonal.create",
                    "pricing.calendar.seasonal.delete",
                    "pricing.calendar.seasonal.update",
                    "pricing.calendar.weekend.delete",
                    "pricing.calendar.weekend.upsert",
                    "pricing.currency.convert",
                    "pricing.rule.activate",
                    "pricing.rule.create", "pricing.rule.deactivate",
                    "pricing.rule.delete")),
            Map.entry("marketplace-provider", List.of(
                    "provider.business-hours.replace",
                    "provider.claim.profile.seed", "provider.claim.review",
                    "provider.claim.submit", "provider.claim.withdraw",
                    "provider.create", "provider.fulfillment-location.update",
                    "provider.rating.stats", "provider.service-areas.add",
                    "provider.service-areas.remove", "provider.services.add",
                    "provider.services.move", "provider.services.remove",
                    "provider.services.update", "provider.suspend",
                    "provider.team.add", "provider.team.list", "provider.team.revoke",
                    "provider.update", "provider.verification.confirm",
                    "provider.verification.reject", "provider.verification.submit",
                    "provider.verify")),
            Map.entry("marketplace-realestate", List.of("realestate.property.upsert")),
            Map.entry("marketplace-reviews", List.of(
                    "review.create", "review.create.organic", "review.create.reverse",
                    "review.moderate.approve", "review.moderate.hide",
                    "review.moderate.reject", "review.reply", "review.update",
                    "review.vote", "review.vote.remove")),
            Map.entry("marketplace-platform-infra", List.of("email.send")));

    private Path repoRoot() {
        Path fromModule = Paths.get("../");
        if (Files.isDirectory(fromModule.resolve(".github"))) {
            return fromModule;
        }
        return Paths.get(".");
    }

    @Test
    void observationAspectSwitchesAreLive() throws IOException {
        // 1) yml switch: management.observations.annotations.enabled=true
        String yml = Files.readString(repoRoot()
                .resolve("marketplace-app/src/main/resources/application.yml"));
        Yaml yaml = new Yaml();
        Map<String, Object> root = yaml.load(yml);
        @SuppressWarnings("unchecked")
        Map<String, Object> management = (Map<String, Object>) root.get("management");
        assertThat(management).as("management section must exist").isNotNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> observations = (Map<String, Object>) management.get("observations");
        assertThat(observations).as("management.observations must exist").isNotNull();
        assertThat(observations.get("annotations"))
                .as("management.observations.annotations must exist")
                .isNotNull();
        @SuppressWarnings("unchecked")
        Map<String, Object> annotations = (Map<String, Object>) observations.get("annotations");
        assertThat(annotations.get("enabled"))
                .as("management.observations.annotations.enabled must be true — "
                        + "without it the ObservedAspect never registers and every "
                        + "@Observed in the reactor is dead config")
                .isEqualTo(true);

        // 2) aspectj weaver on the classpath (platform-infera pom, BOM version)
        String infraPom = Files.readString(repoRoot()
                .resolve("marketplace-platform-infra/pom.xml"));
        assertThat(infraPom)
                .as("spring-boot-starter-aspectj must stay a dependency of "
                        + "marketplace-platform-infra — ObservedAspectConfiguration is "
                        + "@ConditionalOnClass(ObservedAspect + Advice) and the weaver "
                        + "is what satisfies the Advice half")
                .contains("spring-boot-starter-aspectj");
    }

    @Test
    void observedInventoryMatchesThePinExactly() throws IOException {
        Map<String, List<String>> actual = scanInventory();
        Map<String, List<String>> expected = new TreeMap<>(EXPECTED);

        assertThat(new TreeMap<>(actual))
                .as("the @Observed inventory must match the pin exactly — a missing "
                        + "entry means a business command went dark; an extra entry "
                        + "means someone added an observation outside the "
                        + "commands-not-reads policy (update this pin deliberately "
                        + "in the same PR)")
                .containsExactlyEntriesOf(expected);
    }

    /**
     * Scans every module's main sources for @Observed(name="...") and groups
     * the names by Maven module. testFixtures and test sources are excluded.
     *
     * <p>Names are deduplicated: the inventory is a set of observation NAMES
     * per module, not a count of annotated methods. One command may expose
     * several proxy-visible entry forms (e.g. {@code catalog.create.listing}
     * — the six-argument SPI/GraphQL form and the seven-argument REST form
     * after I6): every external call crosses the proxy exactly once at its
     * own entry form (the official AOP self-invocation rule — the delegation
     * between the forms runs unproxied and cannot double-count), so both
     * forms legitimately carry the SAME name. A duplicate NAME in the scan
     * is that pattern, not a new observation.
     */
    private Map<String, List<String>> scanInventory() throws IOException {
        Map<String, List<String>> byModule = new HashMap<>();
        try (Stream<Path> files = Files.walk(repoRoot())) {
            files.filter(p -> {
                        String s = p.toString().replace('\\', '/');
                        return s.contains("/src/main/java/")
                                && s.endsWith(".java")
                                && s.contains("/marketplace-");
                    })
                    .forEach(p -> {
                        String module = moduleOf(p);
                        try {
                            Matcher m = OBSERVED.matcher(Files.readString(p));
                            while (m.find()) {
                                byModule.computeIfAbsent(module, k -> new java.util.ArrayList<>())
                                        .add(m.group(1));
                            }
                        } catch (IOException e) {
                            throw unChecked(e);
                        }
                    });
        }
        byModule.replaceAll((k, v) -> v.stream().sorted().distinct().toList());
        return byModule;
    }

    private static String moduleOf(Path p) {
        for (Path seg : p) {
            String s = seg.toString();
            if (s.startsWith("marketplace-")) {
                return s;
            }
        }
        return "unknown";
    }

    private static RuntimeException unChecked(IOException e) {
        return new RuntimeException(e);
    }
}
