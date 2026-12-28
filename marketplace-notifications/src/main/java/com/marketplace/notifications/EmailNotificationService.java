package com.marketplace.notifications;

import com.marketplace.shared.api.UserLookupPort;
import com.marketplace.shared.email.EmailSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Sends notification emails as part of the transactional event listener for notifications.
 *
 * <p>The {@link NotificationEventListener} methods are annotated with
 * {@link org.springframework.modulith.events.ApplicationModuleListener}, which runs each
 * listener in its own {@code REQUIRES_NEW} transaction. The emails sent here participate in
 * that transaction: if sending fails, the exception propagates out of the listener, the
 * listener transaction rolls back, and the {@link org.springframework.modulith.events.EventPublicationRegistry}
 * keeps the publication entry uncompleted so that retry mechanisms can be deployed.
 *
 * <p>Official reference — Spring Modulith Events:
 * <a href="https://docs.spring.io/spring-modulith/reference/events.html">
 * "Each transactional event listener is wrapped into an aspect that marks that log entry as
 * completed if the execution of the listener succeeds. In case the listener fails, the log entry
 * stays untouched so that retry mechanisms can be deployed."</a>
 */
@Service
public class EmailNotificationService {

    private static final Logger log = LoggerFactory.getLogger(EmailNotificationService.class);

    private final Optional<EmailSender> emailService;
    private final UserLookupPort userLookupPort;

    public EmailNotificationService(Optional<EmailSender> emailService,
                                     UserLookupPort userLookupPort) {
        this.emailService = emailService;
        this.userLookupPort = userLookupPort;
    }

    /**
     * Sends an email notification to a user.
     *
     * <p>If no {@link EmailSender} is configured (e.g., in development),
     * this method is a no-op. If sending fails, the exception propagates so
     * that the listener's transaction rolls back and the event publication
     * registry keeps the publication uncompleted for retry.
     *
     * @param userId    the recipient user ID
     * @param subject   email subject
     * @param template  Thymeleaf template path
     * @param variables template model variables
     */
    public void sendEmail(UUID userId, String subject, String template, Map<String, Object> variables) {
        sendEmail(userId, subject, template, variables, null);
    }

    /**
     * CodeRabbit round 1 on #840 (the delivery identity): the notification's
     * OCCURRENCE key rides through to the transport — the notification's own
     * event identity (its type plus the occurrence-bearing identifiers), so
     * the provider's idempotency distinguishes two distinct occurrences that
     * render identically. Callers without a natural occurrence key (the
     * legacy null-occurrence decline) send NO key: the transport carries NO
     * Idempotency-Key header and the provider never dedupes the request
     * (round 5, 2026-12-01 — the retired content fingerprint collapsed two
     * INDEPENDENT legacy facts that render identically into one provider
     * record and silently dropped the second email).
     *
     * <p><b>Current payload policy (fail-closed, documented — owner gate
     * #857 open):</b> the key stays stable across redelivery attempts while
     * the payload (recipient address resolved per attempt, subject,
     * variables) must ALSO stay stable — the transport's documented
     * contract is "stable occurrence key AND stable payload"; a payload
     * drift on the same key is rejected by the provider with 409 until
     * its bounded retention window expires, which keeps the failure
     * explicit rather than silently re-keying or silently re-delivering
     * a changed payload. Whether this layer should instead re-key when the
     * payload changes is a REGISTERED owner decision (issue #857, the
     * CodeRabbit full review on 41b2432ac5, finding 2): pin-payload vs
     * key-follows-payload is a product-policy fork this method does not
     * decide unilaterally.</p>
     */
    public void sendEmail(UUID userId, String subject, String template, Map<String, Object> variables,
                          String deliveryKey) {
        emailService.ifPresent(es ->
                userLookupPort.findById(userId).ifPresent(user -> {
                    es.send(user.email(), subject, template, variables, deliveryKey);
                    log.info("Email notification sent: userId={}, subject={}", userId, subject);
                })
        );
    }
}
