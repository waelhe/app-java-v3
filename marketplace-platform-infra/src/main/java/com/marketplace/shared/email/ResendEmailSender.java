package com.marketplace.shared.email;

import java.util.List;
import java.util.Map;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.micrometer.observation.annotation.Observed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.resilience.annotation.ConcurrencyLimit;
import org.springframework.web.client.RestClient;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

/**
 * Resend HTTPS implementation of the platform's transactional email contract.
 *
 * <p>The idempotency key rides the caller's DELIVERY KEY — the
 * notification's occurrence identity (CodeRabbit round 1: two distinct
 * occurrences that render identically must never collapse into one provider
 * idempotency record). A caller that cannot supply an occurrence key (the
 * legacy null-occurrence decline) sends NO key at all: the request carries
 * NO Idempotency-Key header and Resend never dedupes it (round 5,
 * 2026-12-01: the retired content fingerprint — SHA-256 of from/to/subject/
 * rendered HTML — collapsed two INDEPENDENT legacy facts that render
 * identically into one provider record, and Resend answered the first
 * request's result without sending the second email for 24 hours — resend
 * .com/docs/dashboard/emails/idempotency-keys; the in-app notification
 * stayed but the second legacy comment's/reaction's email vanished
 * silently). The honest trade: an ambiguous retry of the SAME legacy
 * delivery may re-send a rare duplicate — accepted over silently dropping
 * an independent fact's email. Event callers supply an occurrence key and
 * keep the body stable across retries. Resend retains keys for 24 hours;
 * this is a bounded retry safeguard, not a claim of permanent exactly-once
 * delivery. A durable event/delivery identifier is still required for
 * stronger long-term deduplication.
 */
public class ResendEmailSender implements EmailSender {

    private static final Logger log = LoggerFactory.getLogger(ResendEmailSender.class);

    private final RestClient restClient;
    private final TemplateEngine templateEngine;
    private final String from;

    public ResendEmailSender(RestClient restClient, TemplateEngine templateEngine,
            MailChannelProperties mailProperties) {
        this.restClient = restClient;
        this.templateEngine = templateEngine;
        this.from = mailProperties.from();
    }

    /**
     * The legacy 4-arg entry (finding 840-2, CodeRabbit round 2 on #840):
     * the resilience annotations must ride THIS overload too — a caller
     * holding the {@link EmailSender} interface enters here, and a plain
     * {@code this.send(...)} call bypasses the Spring proxy (documented
     * self-invocation semantics), losing retry/circuit/concurrency/observation.
     * Annotating BOTH overloads keeps the interface contract identical on
     * the SMTP and Resend transports (the SMTP bean annotates its concrete
     * 4-arg method; annotations are not inherited through delegation).
     */
    @Override
    @Retry(name = "mailSend")
    @CircuitBreaker(name = "mailSend")
    @ConcurrencyLimit(3)
    @Observed(name = "email.send")
    public void send(String to, String subject, String template, Map<String, Object> variables) {
        send(to, subject, template, variables, null);
    }

    /**
     * CodeRabbit round 1 (major — the delivery identity): the idempotency
     * key rides the notification's OCCURRENCE identity when the caller
     * carries one, never the rendered-content fingerprint. Two distinct
     * occurrences that render identically (two messages of one
     * conversation: same subject, same template, same composed text) kept
     * collapsing into one provider idempotency record — the second email
     * silently never went out while its event completed as delivered.
     * With no caller key the transport deliberately omits the
     * {@code Idempotency-Key} header: Resend does not deduplicate that request.
     * This avoids suppressing two independent legacy occurrences whose
     * rendered bodies happen to be identical. The trade-off is that an
     * ambiguous retry of a keyless legacy event can send a duplicate; modern
     * retryable events must carry a stable occurrence key and stable body,
     * as the password-reset flow now does. The
     * resilience annotations live HERE (the once-annotated legacy overload
     * delegates into this method, so retry/circuit/observation wrap the
     * actual network call exactly once per send).
     */
    @Override
    @Retry(name = "mailSend")
    @CircuitBreaker(name = "mailSend")
    @ConcurrencyLimit(3)
    @Observed(name = "email.send")
    public void send(String to, String subject, String template, Map<String, Object> variables,
                     String deliveryKey) {
        try {
            Context context = new Context();
            context.setVariables(variables);
            String html = templateEngine.process(template, context);

            SendEmailRequest request = new SendEmailRequest(from, List.of(to), subject, html);
            // Round 5 (2026-12-01): a null/blank delivery key (the legacy
            // null-occurrence decline) sends NO Idempotency-Key header at
            // all — Resend never dedupes a keyless request. The retired
            // content fingerprint collapsed independent legacy facts that
            // rendered identically into one provider record, silently
            // dropping the second email within 24h (the finding's own
            // scenario); a rare duplicate on an ambiguous retry of the SAME
            // legacy delivery is the accepted, honest trade.
            boolean keyless = deliveryKey == null || deliveryKey.isBlank();

            RestClient.RequestBodySpec spec = restClient.post()
                    .uri("/emails")
                    .contentType(MediaType.APPLICATION_JSON);
            if (!keyless) {
                spec.header("Idempotency-Key", deliveryKey);
            }
            SendEmailResponse response = spec
                    .body(request)
                    .retrieve()
                    .body(SendEmailResponse.class);

            if (response == null || response.id() == null || response.id().isBlank()) {
                throw new IllegalStateException("Resend returned no email id");
            }

            log.info("Email accepted by Resend: providerMessageId={}, template={}",
                    response.id(), template);
        } catch (Exception ex) {
            log.error("Failed to send email via Resend: template={}", template, ex);
            throw new EmailSendException("Failed to send email via Resend", ex);
        }
    }

    private record SendEmailRequest(String from, List<String> to, String subject, String html) {
    }

    private record SendEmailResponse(String id) {
    }
}
