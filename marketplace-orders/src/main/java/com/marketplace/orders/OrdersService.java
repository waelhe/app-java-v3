package com.marketplace.orders;

import com.marketplace.shared.api.BadRequestException;
import com.marketplace.shared.api.CommercialPricingPort;
import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.OrderCancelledEvent;
import com.marketplace.shared.api.OrderConfirmedEvent;
import com.marketplace.shared.api.OrderFulfilledEvent;
import com.marketplace.shared.api.OrderPaymentPort;
import com.marketplace.shared.api.OrderDeliveryPort;
import com.marketplace.shared.api.OrderDeliveryDetails;
import com.marketplace.shared.api.PaymentIntentDetails;
import com.marketplace.shared.api.PaymentIntentLookupPort;
import com.marketplace.shared.api.ProductPricingPort;
import com.marketplace.shared.api.ProductStockPort;
import com.marketplace.shared.api.ResourceNotFoundException;
import com.marketplace.shared.security.CurrentUserProvider;
import io.github.resilience4j.ratelimiter.annotation.RateLimiter;
import io.micrometer.observation.annotation.Observed;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A-11 (compliance plan wave C: C.1) — the order machine: cart to order to
 * fulfillment, an event-driven state machine per the Modulith events
 * contract ("the publisher publishes the event in its own transaction; the
 * {@code @ApplicationModuleListener} consumer runs AFTER_COMMIT in an
 * independent REQUIRES_NEW unit" — reference/events.html): every
 * transition flips the state, stamps its clock, and publishes its
 * cross-boundary event in the ONE transaction, so the row and the registry
 * entry commit atomically and a consumer failure never rolls the business
 * state back.
 *
 * <p><b>Transition guards:</b> an illegal transition answers
 * {@code ConflictException} (the house 409 contract) naming the machine's
 * edge — the invariant lives in the service (the single writer), is pinned
 * by the DB status CHECK (V113 — membership set), and audited by Envers
 * (one revision per transition).
 *
 * <p><b>The PLACED-no-event discipline (the A-03 measured lesson
 * institutionalized):</b> placement publishes nothing — it is the buyer's
 * own intra-module write, and "an event without a listener is a measured
 * defect". CONFIRMED, FULFILLED and CANCELLED publish their events (the
 * notifications late-lander listeners recorded in the parallel contracts
 * ledger).
 *
 * <p><b>Privacy contract (the A-03 404/403 precedent for private
 * artifacts):</b> reads answer an honest 404 to anyone but the buyer or
 * ADMIN — existence itself is not public information.
 *
 * <p>Stage 6 (ADR-0002 — the commerce fit-gap closure): the cart's amount
 * SOURCE is the store's authoritative pricing ({@link ProductPricingPort}
 * — no caller-supplied amount exists anywhere on the write path, the
 * boundary this unit itself documented); placement reserves the lines'
 * stock through {@link ProductStockPort} (the whole-map atomic write — a
 * failed reservation rolls the placement back) and freezes the CURRENT
 * authoritative price as the buyer-agreement record; cancellation releases
 * the reservation (and the payment engine settles the money through
 * {@code OrderCancelledEvent}); fulfillment commits the reservation into
 * real deductions.
 *
 * <p>Stage ADR-0010 (the ADR-0002 deferral opened): the placement SPLITS a
 * mixed-seller cart into one order per seller — the {@code orders.seller_id}
 * single-value invariant and the ledger's per-seller settlement stand
 * UNCHANGED (one order carries one seller); the split is a cart-level
 * fact. The whole-cart reservation stays all-or-nothing across ALL groups,
 * the cart tombstones once, and PLACED still publishes nothing.
 */
@Service
public class OrdersService implements OrderDeliveryPort {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(OrdersService.class);

    private final CartRepository cartRepository;
    private final CartItemRepository cartItemRepository;
    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final CurrentUserProvider currentUserProvider;
    private final ApplicationEventPublisher eventPublisher;
    private final ProductPricingPort productPricingPort;
    private final ProductStockPort productStockPort;
    private final OrderPaymentPort orderPaymentPort;
    private final CommercialPricingPort commercialPricingPort;
    private final OrderPriceComponentRepository orderPriceComponentRepository;
    private final com.marketplace.shared.api.CheckoutDeliveryPort checkoutDeliveryPort;
    private final PaymentIntentLookupPort paymentIntentLookupPort;
    private final OrderReturnRepository orderReturnRepository;

    public OrdersService(CartRepository cartRepository,
                         CartItemRepository cartItemRepository,
                         OrderRepository orderRepository,
                         OrderItemRepository orderItemRepository,
                         CurrentUserProvider currentUserProvider,
                         ApplicationEventPublisher eventPublisher,
                         ProductPricingPort productPricingPort,
                         ProductStockPort productStockPort,
                         OrderPaymentPort orderPaymentPort,
                         CommercialPricingPort commercialPricingPort,
                         OrderPriceComponentRepository orderPriceComponentRepository,
                         com.marketplace.shared.api.CheckoutDeliveryPort checkoutDeliveryPort,
                         PaymentIntentLookupPort paymentIntentLookupPort,
                         OrderReturnRepository orderReturnRepository) {
        this.cartRepository = cartRepository;
        this.cartItemRepository = cartItemRepository;
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.currentUserProvider = currentUserProvider;
        this.eventPublisher = eventPublisher;
        this.productPricingPort = productPricingPort;
        this.productStockPort = productStockPort;
        this.orderPaymentPort = orderPaymentPort;
        this.commercialPricingPort = commercialPricingPort;
        this.orderPriceComponentRepository = orderPriceComponentRepository;
        this.checkoutDeliveryPort = checkoutDeliveryPort;
        this.paymentIntentLookupPort = paymentIntentLookupPort;
        this.orderReturnRepository = orderReturnRepository;
    }

    // ------------------------------------------------------------------
    // The cart (the buyer's single live draft)
    // ------------------------------------------------------------------

    /**
     * Idempotent by construction: V113's partial-unique index guarantees at
     * most one ACTIVE cart per consumer, so the absent case creates the
     * one row the index will ever admit for this buyer.
     */
    @Transactional
    public Cart getOrCreateActiveCart(UUID consumerId) {
        return cartRepository.findByConsumerIdAndStatus(consumerId, CartStatus.ACTIVE)
                .orElseGet(() -> cartRepository.save(Cart.activeFor(consumerId)));
    }

    /**
     * Adds a line (or raises the quantity when the SAME purchasable unit
     * is already in the cart — the union key collapses the duplicate add
     * into the quantity bump: the product-level line for a product, the
     * variant's own line for a variant).
     *
     * <p><b>The amount-source boundary (ADR-0002 — the closure of the
     * documented TODO):</b> the line's amount is the store's authoritative
     * pricing, resolved through {@link ProductPricingPort} INSIDE this
     * transaction — no caller-supplied amount exists on the write path.
     * A non-ACTIVE product (suspended/archived/deleted) answers the house
     * 409: the storefront read already hides it, and the write path
     * re-checks the state at its own boundary.
     *
     * <p><b>ADR-0012 (the cart-integration slice): the variant line.</b>
     * A non-null {@code variantId} buys the VARIANT under the product:
     * the amount is the VARIANT's own authoritative price, and the
     * purchasability is BOTH shelf states (the parent's and the variant's
     * — Saleor's publication rule: a suspended product hides its
     * variants). The service resolves the variant's OWN parent and
     * validates it IS the request's product — a mismatch is a client
     * inconsistency that answers 400, never a silent re-point (the same
     * never-trust-caller-input boundary the amount fields obey). A null
     * {@code variantId} keeps the zero-variant rule untouched: the
     * product-level price and shelf stay the authoritative record.
     */
    @Transactional
    public CartItem addCartItem(UUID consumerId, UUID productId, UUID variantId, int quantity) {
        final long unitAmountMinor;
        final String currency;
        if (variantId != null) {
            ProductPricingPort.VariantPrice variant = productPricingPort.priceOfVariant(variantId);
            if (!variant.productId().equals(productId)) {
                throw new BadRequestException("Variant " + variantId + " belongs to product "
                        + variant.productId() + ", not " + productId
                        + " — the line's product must be the variant's own parent");
            }
            if (!variant.purchasable()) {
                throw new ConflictException("Variant " + variantId + " is not purchasable — product "
                        + productId + " is " + variant.productStorefront()
                        + ", variant is " + variant.variantStorefront()
                        + " (both must be ACTIVE)");
            }
            unitAmountMinor = variant.priceMinor();
            currency = variant.currency();
        } else {
            ProductPricingPort.ProductPrice price = productPricingPort.priceOf(productId);
            if (price.storefront() != ProductPricingPort.StorefrontState.ACTIVE) {
                throw new ConflictException("Product " + productId + " is " + price.storefront()
                        + " — only ACTIVE products are purchasable");
            }
            unitAmountMinor = price.priceMinor();
            currency = price.currency();
        }
        Cart cart = getOrCreateActiveCart(consumerId);
        java.util.Optional<CartItem> existing = variantId != null
                ? cartItemRepository.findByCartIdAndProductIdAndVariantId(cart.getId(), productId, variantId)
                : cartItemRepository.findByCartIdAndProductIdAndVariantIdIsNull(cart.getId(), productId);
        return existing
                .map(line -> {
                    line.updateQuantity(line.getQuantity() + quantity);
                    return line;
                })
                .orElseGet(() -> cartItemRepository.save(
                        CartItem.of(cart.getId(), productId, variantId, quantity,
                                unitAmountMinor, currency)));
    }

    @Transactional
    public void removeCartItem(UUID consumerId, UUID itemId) {
        Cart cart = cartRepository.findByConsumerIdAndStatus(consumerId, CartStatus.ACTIVE)
                .orElseThrow(() -> new ResourceNotFoundException("Cart"));
        CartItem item = cartItemRepository.findById(itemId)
                .filter(i -> i.getCartId().equals(cart.getId()))
                .orElseThrow(() -> new ResourceNotFoundException("CartItem", itemId));
        cartItemRepository.delete(item);
    }

    @Transactional(readOnly = true)
    public List<CartItem> getActiveCartItems(UUID consumerId) {
        return cartRepository.findByConsumerIdAndStatus(consumerId, CartStatus.ACTIVE)
                .map(cart -> cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(cart.getId()))
                .orElse(List.of());
    }

    // ------------------------------------------------------------------
    // The machine (place -> confirm -> fulfill; cancel from the open states)
    // ------------------------------------------------------------------

    /**
     * Cart to order(S) — the Phase-3 shape (no fulfillment selection):
     * delegates with no voucher and no method (the legacy contract).
     */
    @Transactional
    @Observed(name = "order.place")
    public List<OrderDetail> place(UUID consumerId) {
        return place(consumerId, null, null);
    }
    @Transactional
    @Observed(name = "order.place")
    public List<OrderDetail> place(UUID consumerId, String voucherCode) {
        return place(consumerId, voucherCode, null);
    }

    /**
     * Cart to order(S): the placement transaction — the order row(S), every
     * snapshot line, the frozen COMMERCIAL BREAKDOWN, the frozen FULFILLMENT
     * SELECTION, and the cart's CHECKED_OUT tombstone commit together, or
     * nothing does.
     *
     * <p><b>The V224 checkout selection (the architecture §3.2 Mode B):</b>
     * a PLATFORM_DELIVERY selection resolves EVERY seller group's fare
     * through {@link com.marketplace.shared.api.CheckoutDeliveryPort}
     * INSIDE this transaction — the fee is a synchronous prerequisite of
     * the agreement (exactly like stock), an unserviceable group refuses
     * the whole placement with the honest 409, and the frozen amount joins
     * the order's total (its ONE payment intent carries it — the delivery
     * legs created after confirmation never charge again). PICKUP freezes
     * the method with no destination and no fee. A null selection keeps
     * the legacy shape (the #604 manual add-on path stays available for
     * exactly these orders).
     *
     * <p><b>F-002 (the CodeRabbit review's per-key isolation Major): the
     * GLOBAL aggregate tier.</b> The per-buyer budget lives at the HTTP edge
     * ({@code orderplaceperbuyer} on the controller); this aggregate
     * backstop ({@code orderplace}, 100/min per instance — the write path's
     * own ceiling, the same level as the house default) bounds a
     * DISTRIBUTED (multi-account) placement flood before it reaches the
     * stock-reservation write. Fail-fast 429 RL-001, never queueing.</p>
     */
    @RateLimiter(name = "orderplace")
    @Transactional
    @Observed(name = "order.place")
    public List<OrderDetail> place(UUID consumerId, String voucherCode,
                                   FulfillmentSelection fulfillment) {
        if (fulfillment != null && fulfillment.method() == FulfillmentMethod.PLATFORM_DELIVERY) {
            fulfillment.requireDestination();
        }
        Cart cart = cartRepository.findByConsumerIdAndStatus(consumerId, CartStatus.ACTIVE)
                .orElseThrow(() -> new ConflictException(
                        "No active cart to place: the buyer's draft is empty"));
        // The lines read in their TOTAL ORDER (the R4 pattern): the
        // grouping's first entry — and with it the response's PRIMARY
        // order — is the earliest-added line's seller, deterministically,
        // never whichever way a planner chose to scan the rows.
        List<CartItem> lines = cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(cart.getId());
        if (lines.isEmpty()) {
            throw new ConflictException("Cannot place an order from an empty cart");
        }
        // The Phase-3 re-pricing walk: the pricing policy layer resolves
        // each line's EFFECTIVE unit (the catalog's own record — identity,
        // both shelf states, base price — with an active price-list entry
        // OVERRIDING the amount). The reserved maps split the same way, so
        // the whole-cart all-or-nothing reservation spans BOTH the product
        // shelves and the variant shelves (a refusal of either rolls the
        // WHOLE placement back — no order row in ANY group, no partial hold).
        java.util.Map<UUID, List<CartItem>> groups = new java.util.LinkedHashMap<>();
        java.util.List<ProductStockPort.StockLine> productStockLines = new java.util.ArrayList<>();
        java.util.List<ProductStockPort.StockLine> variantStockLines = new java.util.ArrayList<>();
        for (CartItem line : lines) {
            final UUID sellerId;
            final String effectiveCurrency;
            final long effectivePriceMinor;
            CommercialPricingPort.ResolvedUnitPrice resolved =
                    commercialPricingPort.resolveUnitPrice(line.getProductId(), line.getVariantId());
            if (!resolved.purchasable()) {
                throw new ConflictException("Cart line " + line.getId() + " is no longer "
                        + "purchasable — " + resolved.refusal());
            }
            sellerId = resolved.providerId();
            effectiveCurrency = resolved.currency();
            effectivePriceMinor = resolved.priceMinor();
            if (line.getVariantId() != null) {
                variantStockLines.add(new ProductStockPort.StockLine(
                        line.getVariantId(), line.getQuantity()));
            } else {
                productStockLines.add(new ProductStockPort.StockLine(
                        line.getProductId(), line.getQuantity()));
            }
            if (!line.getCurrency().equals(effectiveCurrency)) {
                throw new ConflictException("Cart line " + line.getId() + " carries "
                        + line.getCurrency() + " but the purchasable unit now prices in "
                        + effectiveCurrency + " — re-add the line before placing");
            }
            if (effectivePriceMinor != line.getUnitAmountMinor()) {
                line.updateUnitAmountMinor(effectivePriceMinor);
            }
            groups.computeIfAbsent(sellerId, k -> new java.util.ArrayList<>()).add(line);
        }
        // One currency per order: a seller group whose re-priced lines
        // carry mixed currencies cannot freeze into one order — the honest
        // 409 (the ADR-0002 stale-currency contract, per group).
        for (java.util.Map.Entry<UUID, List<CartItem>> group : groups.entrySet()) {
            String first = group.getValue().get(0).getCurrency();
            boolean mixed = group.getValue().stream().anyMatch(line -> !first.equals(line.getCurrency()));
            if (mixed) {
                throw new ConflictException("Seller " + group.getKey() + " lines carry mixed currencies"
                        + " — one currency per order (re-add the lines before placing)");
            }
        }
        // The V224 fare walk — BEFORE any stock moves (the fee is a
        // synchronous prerequisite of the agreement, exactly like the
        // price walk above it): every seller group resolves its own
        // platform-delivery fee inside this transaction; an unserviceable
        // group refuses the whole placement with the stock untouched.
        java.util.Map<UUID, Long> shippingBySeller = new java.util.LinkedHashMap<>();
        if (fulfillment != null && fulfillment.method() == FulfillmentMethod.PLATFORM_DELIVERY) {
            for (UUID sellerId : groups.keySet()) {
                var option = checkoutDeliveryPort.fareFor(sellerId,
                        fulfillment.destinationLatitude(), fulfillment.destinationLongitude());
                if (!option.serviceable()) {
                    throw new ConflictException("Seller " + sellerId + " has no platform "
                            + "delivery to this destination — " + option.refusal()
                            + " (remove the seller's lines or choose pickup)");
                }
                String groupCurrency = groups.get(sellerId).get(0).getCurrency();
                if (!groupCurrency.equalsIgnoreCase(option.currency())) {
                    throw new ConflictException("Delivery fare is configured in "
                            + option.currency() + " but the order prices in " + groupCurrency
                            + " — delivery cannot join this order's agreement");
                }
                shippingBySeller.put(sellerId, option.feeMinor());
            }
        }
        // The whole-cart atomic reservation — a zero row anywhere answers
        // 409 and rolls the WHOLE placement back (no order row in ANY
        // group, no partial hold). ADR-0012: the reservation spans BOTH
        // the product-level lines and the variant lines — two calls, ONE
        // transaction, so the all-or-nothing law crosses the shelves.
        if (!productStockLines.isEmpty()) {
            productStockPort.reserve(ProductStockPort.StockLine.asMap(productStockLines));
        }
        if (!variantStockLines.isEmpty()) {
            productStockPort.reserveVariants(ProductStockPort.StockLine.asMap(variantStockLines));
        }
        List<OrderDetail> placed = new java.util.ArrayList<>(groups.size());
        boolean primaryGroup = true;
        for (java.util.Map.Entry<UUID, List<CartItem>> group : groups.entrySet()) {
            UUID sellerId = group.getKey();
            List<CartItem> groupLines = group.getValue();
            long subtotal = 0;
            for (CartItem line : groupLines) {
                subtotal += line.lineTotalMinor();
            }
            String groupCurrency = groupLines.get(0).getCurrency();
            // The Phase-3 breakdown: the pricing module's explicit policies
            // computed for THIS order and FROZEN here — promotion (best
            // single applicable), the ONE voucher (the PRIMARY order only:
            // a placement redeems its voucher exactly once, never per
            // sibling — the single-redemption law), and the jurisdiction's
            // tax component. computeBreakdown is a read; the voucher's
            // redemption (the locked write) follows the order row below.
            String groupVoucher = primaryGroup ? voucherCode : null;
            CommercialPricingPort.CommercialBreakdown breakdown = commercialPricingPort
                    .computeBreakdown(consumerId, subtotal, groupCurrency, groupVoucher);
            long shippingMinor = shippingBySeller.getOrDefault(sellerId, 0L);
            Order order = orderRepository.save(Order.placedWithFulfillment(
                    consumerId, groupCurrency, sellerId,
                    breakdown.subtotalMinor(),
                    breakdown.promotionDiscountMinor() + breakdown.voucherDiscountMinor(),
                    breakdown.taxMinor(), breakdown.taxInclusive(),
                    fulfillment == null ? null : fulfillment.method(),
                    fulfillment == null ? null : fulfillment.destinationAddress(),
                    fulfillment == null ? null : fulfillment.destinationLatitude(),
                    fulfillment == null ? null : fulfillment.destinationLongitude(),
                    shippingMinor));
            freezePriceComponents(order, breakdown);
            // The voucher settlement — INSIDE this placement transaction:
            // the redemption re-validates under the voucher row's
            // pessimistic lock and a refusal rolls the WHOLE placement back
            // (no order row in ANY group survives an over-limit voucher).
            if (groupVoucher != null && !groupVoucher.isBlank()) {
                commercialPricingPort.settleVoucher(order.getId(), consumerId, groupVoucher,
                        breakdown.voucherDiscountMinor(), groupCurrency);
            }
            List<OrderItem> frozen = new java.util.ArrayList<>(groupLines.size());
            for (CartItem line : groupLines) {
                frozen.add(orderItemRepository.save(OrderItem.snapshotOf(order.getId(), line)));
            }
            order.markStockReserved();
            placed.add(new OrderDetail(order, List.copyOf(frozen)));
            primaryGroup = false;
        }
        cart.checkOut(Instant.now());
        cartRepository.save(cart);
        // PLACED publishes nothing — the A-03 discipline (no event without a
        // listener); the machine's cross-boundary information begins at
        // CONFIRMED (and the cancellation edge's OrderCancelledEvent).
        return List.copyOf(placed);
    }

    /**
     * The Phase-3 freeze: the breakdown's itemized components written once
     * beside their order (the study's §3.4 auditable monetary breakdown —
     * every rule that touched the agreement leaves its reference and its
     * amount). Zero-amount components are still recorded (the explicit
     * absence of a rule is itself an auditable fact: an INCLUSIVE 0% tax
     * policy froze the tax at zero).
     */
    private void freezePriceComponents(Order order,
                                       CommercialPricingPort.CommercialBreakdown breakdown) {
        String currency = order.getCurrency();
        if (breakdown.promotionId() != null) {
            orderPriceComponentRepository.save(OrderPriceComponent.promotionOf(
                    order.getId(), breakdown.promotionId(), breakdown.promotionName(),
                    breakdown.promotionDiscountMinor(), currency));
        }
        if (breakdown.voucherId() != null) {
            orderPriceComponentRepository.save(OrderPriceComponent.voucherOf(
                    order.getId(), breakdown.voucherId(), breakdown.voucherCode(),
                    breakdown.voucherDiscountMinor(), currency));
        }
        if (breakdown.taxCountry() != null) {
            orderPriceComponentRepository.save(OrderPriceComponent.taxOf(
                    order.getId(), breakdown.taxCountry(),
                    breakdown.taxInclusive() ? "INCLUSIVE" : "EXCLUSIVE",
                    breakdown.taxRateBps(), breakdown.taxMinor(), currency));
        }
    }

    /**
     * PLACED → CONFIRMED. The merchant-side acceptance surface (the store's
     * merchant console arrives with C.7/M1 — the machine and its guard are
     * the load-bearing machinery today, exercised by the journey gate).
     */
    @Transactional
    @Observed(name = "order.confirm")
    public Order confirm(UUID orderId) {
        Order order = requireOrder(orderId);
        requireStatus(order, OrderStatus.PLACED, "confirm");
        order.confirm(Instant.now());
        Order saved = orderRepository.save(order);
        eventPublisher.publishEvent(new OrderConfirmedEvent(order.getId(), order.getConsumerId()));
        return saved;
    }

    /**
     * CONFIRMED → FULFILLED (terminal). The delivery completion — and the
     * stock's commit edge (ADR-0002): the reservation becomes a real
     * deduction, exactly once (the machine's guard is the idempotency).
     *
     * <p><b>The V224 multi-leg law:</b> a leg's DELIVERED event fulfills
     * the order only when it was the LAST active leg — an order split
     * into several packages fulfills when EVERY package reaches its
     * terminal state; a completing non-final leg is a logged no-op (the
     * event's redelivery stays safe by the same state guard).
     */
    @Override
    @Transactional
    @Observed(name = "order.fulfill.delivery")
    public void fulfillFromDelivery(UUID orderId, UUID deliveryRequestId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order", orderId));
        // The multi-leg law's completion edge (the review's Major finding,
        // root-caused): on a checkout-selected platform delivery ANY leg
        // of the order may be the last one — split legs never ride the
        // order's primary link, and a cancelled primary clears it, so the
        // link equality only rules the manual #604 path (where the leg IS
        // the order's one delivery). The idempotency follows the same
        // law: a redelivered event for ANY leg of a fulfilled platform
        // order is the no-op it always was for the primary.
        boolean platformDelivery =
                order.getFulfillmentMethod() == FulfillmentMethod.PLATFORM_DELIVERY;
        if (order.getStatus() == OrderStatus.FULFILLED
                && (platformDelivery || deliveryRequestId.equals(order.getDeliveryRequestId()))) {
            return;
        }
        if (order.getStatus() != OrderStatus.CONFIRMED) {
            throw new ConflictException("Delivery completion does not match the confirmed linked order");
        }
        // A leg completing beside still-active siblings: the order waits —
        // the multi-leg law.
        if (platformDelivery) {
            if (checkoutDeliveryPort.remainingActiveLegs(orderId) > 0) {
                return;
            }
        } else if (!deliveryRequestId.equals(order.getDeliveryRequestId())) {
            throw new ConflictException("Delivery completion does not match the confirmed linked order");
        }
        // F-001 (this review's second Major + its follow-up): the
        // delivery-completion lever is the SAME completion edge as the seller's
        // direct one — it writes the terminal FULFILLED and commits the
        // reserved stock — so the capture gate applies here too: the same
        // locked read (the intent row's PESSIMISTIC_WRITE, serialized against
        // a concurrent refund's intent UPDATE) and the same zero-total
        // exemption.
        //
        // The failure behavior rides the Modulith at-least-once contract —
        // THE COMPLETION PATH IS THE RETRIED EVENT ITSELF: the refusal throws
        // (the honest 409, exactly like the direct edge's), the
        // DeliveryCompletedEvent publication stays incomplete, and the
        // event-publication registry's resubmission (on restart / the
        // republish) retries this edge — when the capture lands (the intent
        // door stays open for a seller-confirmed unpaid order), the next
        // retry's locked read answers captured and the order completes
        // through THIS delivery-lifecycle edge, respecting the link's
        // ownership. The never-resolving cases (an abandoned unpaid order, a
        // refunded-mid-flight payment) surface as the stale incomplete
        // publication the observability layer (#841) already monitors — the
        // honest operator signal — instead of the silent no-op that leaked
        // the reserved stock invisibly with no completion path at all.
        Long totalMinor = order.getTotalAmountMinor();
        boolean moneyToCapture = totalMinor != null && totalMinor > 0;
        if (moneyToCapture && !paymentIntentLookupPort.isOrderPaymentCapturedForUpdate(orderId)) {
            throw new ConflictException("Order " + orderId
                    + " is not fulfilled from its delivery before its payment is captured"
                    + " — the completion event stays pending and retries when the capture lands");
        }
        Instant at = Instant.now();
        order.fulfill(at);
        if (order.isStockReserved()) {
            productStockPort.commit(productStockMapOf(order.getId()));
            productStockPort.commitVariants(variantStockMapOf(order.getId()));
            order.markStockReleased();
        }
        orderRepository.save(order);
        eventPublisher.publishEvent(new OrderFulfilledEvent(order.getId(), order.getConsumerId()));
    }

    /**
     * CodeRabbit agent findings, row 16 — the aggregate-fulfillment
     * reconciliation: a leg reached a terminal state WITHOUT physical
     * delivery (CANCELLED or FAILED — {@code DeliveryLegTerminatedEvent}),
     * and no DELIVERED event will ever fire for it. The multi-leg law's
     * completion edge only rides DELIVERED, so an order whose LAST active
     * leg terminates after another leg was already delivered would wait
     * forever in CONFIRMED — the stuck state the delivered-goods
     * cancellation guard now refuses to let the buyer escape. This
     * reconciliation reads the aggregate truth and completes the order
     * through the SAME verified edge when the delivery completed in fact:
     * every leg terminal AND at least one delivered.
     *
     * <p>Every other aggregate state is an honest logged no-op (the
     * event's redelivery must never surface as an error — the Modulith
     * resubmission contract): a non-platform order, an order that is not
     * CONFIRMED (already fulfilled/cancelled), legs still in flight, or
     * nothing delivered at all (the all-cancelled aggregate stays
     * cancellable through the existing surface).
     */
    @Transactional
    @Observed(name = "order.fulfill.delivery.reconcile")
    public void reconcileDeliveryTermination(UUID orderId, UUID deliveryRequestId) {
        Order order = orderRepository.findById(orderId).orElse(null);
        if (order == null) {
            log.info("Delivery termination reconciliation no-op: unknown order {} (leg {})",
                    orderId, deliveryRequestId);
            return;
        }
        if (order.getStatus() != OrderStatus.CONFIRMED
                || order.getFulfillmentMethod() != FulfillmentMethod.PLATFORM_DELIVERY) {
            log.info("Delivery termination reconciliation no-op: order {} is {} via {} — "
                            + "only a confirmed platform-delivery order reconciles (leg {})",
                    orderId, order.getStatus(), order.getFulfillmentMethod(), deliveryRequestId);
            return;
        }
        if (checkoutDeliveryPort.remainingActiveLegs(orderId) > 0) {
            log.info("Delivery termination reconciliation no-op: order {} still has active "
                            + "legs (leg {} terminated)", orderId, deliveryRequestId);
            return;
        }
        if (checkoutDeliveryPort.deliveredLegs(orderId) == 0) {
            log.info("Delivery termination reconciliation no-op: order {} has no delivered "
                            + "legs — the aggregate stays cancellable (leg {})", orderId, deliveryRequestId);
            return;
        }
        log.info("Delivery termination reconciliation: order {} completed in fact (leg {} "
                        + "terminated, every leg terminal, at least one delivered) — fulfilling",
                orderId, deliveryRequestId);
        fulfillFromDelivery(orderId, deliveryRequestId);
    }

    @Override
    @Transactional(readOnly = true)
    public OrderDeliveryDetails requireConfirmedOrderForDelivery(UUID orderId, UUID buyerId) {
        Order order = requireOrder(orderId);
        if (!order.getConsumerId().equals(buyerId)) {
            throw new ResourceNotFoundException("Order", orderId);
        }
        if (order.getStatus() != OrderStatus.CONFIRMED || order.getSellerId() == null) {
            throw new ConflictException("Only a confirmed order with a known seller can be delivered");
        }
        return new OrderDeliveryDetails(order.getId(), order.getConsumerId(), order.getSellerId(),
                order.getCurrency(), order.getDeliveryRequestId());
    }

    /**
     * The V224 checkout-integration read: the CONFIRMED order's frozen
     * fulfillment selection — the delivery module's leg-creation listener
     * and the manual add-on guard consume it. The legacy shape (a NULL
     * method) answers the selection with a null method — the caller
     * decides what that means (the manual quoting path stays open for it).
     */
    @Override
    @Transactional(readOnly = true)
    public com.marketplace.shared.api.OrderFulfillmentSelection requireOrderFulfillment(
            UUID orderId, UUID buyerId) {
        return selectionOf(requireOrder(orderId), orderId, buyerId);
    }

    /**
     * Part-2 review round 2 (the full review's measured Major): the SAME
     * frozen selection, read under the order row's write lock — the
     * leg-creation surfaces ({@code DeliveryService.addLegForOrder} and
     * the {@code OrderFulfillmentListener}) serialize with the direct
     * fulfillment gate on the order row itself. The finding's exact
     * interleaving: {@code fulfill} locks the order, counts ZERO active
     * legs and commits — while the split path, reading the order WITHOUT
     * the lock, still saw CONFIRMED and created a live leg after the
     * count and before the commit: an order FULFILLED with a package
     * still in flight. Reading through this method, the leg-creation
     * transaction BLOCKS on the same row lock {@code fulfill} holds,
     * then reads the committed truth (a moved-past order answers the
     * honest 409/404) — the legs and the fulfillment gate are one
     * serialized surface now. The manual quoting path keeps the
     * lock-free read above: a quote creates no leg, and the
     * read-only transaction stays read-only.
     */
    @Override
    @Transactional
    public com.marketplace.shared.api.OrderFulfillmentSelection requireOrderFulfillmentForUpdate(
            UUID orderId, UUID buyerId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order", orderId));
        return selectionOf(order, orderId, buyerId);
    }

    /** The frozen selection's one builder — both reads answer the same facts. */
    private com.marketplace.shared.api.OrderFulfillmentSelection selectionOf(
            Order order, UUID orderId, UUID buyerId) {
        if (!order.getConsumerId().equals(buyerId)) {
            throw new ResourceNotFoundException("Order", orderId);
        }
        if (order.getStatus() != OrderStatus.CONFIRMED || order.getSellerId() == null) {
            throw new ConflictException("Only a confirmed order with a known seller can be delivered");
        }
        return new com.marketplace.shared.api.OrderFulfillmentSelection(
                order.getId(), order.getConsumerId(), order.getSellerId(), order.getCurrency(),
                order.getFulfillmentMethod() == null ? null : order.getFulfillmentMethod().name(),
                order.getShipToAddress(), order.getShipToLatitude(), order.getShipToLongitude(),
                order.getShippingAmountMinor() == null ? 0 : order.getShippingAmountMinor(),
                order.getDeliveryRequestId());
    }

    /**
     * Agent findings 2026-10-26T13:11 export, row 41 — the settlement
     * edge's resolution. The filter pre-guards the SAME two conditions
     * {@link #requireOrderFulfillment} throws on (CONFIRMED + a known
     * seller), so the read answers the selection or the honest absent —
     * an exception is never the events consumer's answer. A seller-first
     * confirmed order still PLACED-confirmed-but-unpaid is present here
     * (CONFIRMED), and its leg is created by THIS edge the moment the
     * payment settles — the confirmation edge alone stopped creating
     * legs on the seller's bare word.
     */
    @Override
    @Transactional(readOnly = true)
    public java.util.Optional<com.marketplace.shared.api.OrderFulfillmentSelection>
    findOrderFulfillmentByPaymentIntent(UUID paymentIntentId) {
        // The order the intent resolved IS the selection's source: the read
        // builds it from the found aggregate in ONE pass. Routing back
        // through requireOrderFulfillment(order.getId(), ...) re-read the
        // row by id (a second query inside the same read-only transaction,
        // and a needless lookup that can only fail where the filter above
        // already succeeded) — the merge of part 3's single-builder
        // selectionOf(order, ...) makes the one-pass form exact, and the
        // transaction bound to this call no longer starts a second read.
        return orderRepository.findByPaymentIntentId(paymentIntentId)
                .filter(order -> order.getStatus() == OrderStatus.CONFIRMED && order.getSellerId() != null)
                .map(order -> selectionOf(order, order.getId(), order.getConsumerId()));
    }

    @Override
    @Transactional
    @Observed(name = "order.delivery.attach")
    public void attachDeliveryRequest(UUID orderId, UUID buyerId, UUID deliveryRequestId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order", orderId));
        if (!order.getConsumerId().equals(buyerId)) {
            throw new ResourceNotFoundException("Order", orderId);
        }
        if (order.getStatus() != OrderStatus.CONFIRMED) {
            throw new ConflictException("Only a confirmed order can be linked to delivery");
        }
        if (order.getDeliveryRequestId() != null
                && !order.getDeliveryRequestId().equals(deliveryRequestId)) {
            throw new ConflictException("Order already has a delivery request");
        }
        order.attachDeliveryRequest(deliveryRequestId);
        orderRepository.save(order);
    }

    @Override
    @Transactional
    @Observed(name = "order.delivery.clear")
    public void clearDeliveryRequest(UUID orderId, UUID deliveryRequestId) {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null) return;
        order.clearDeliveryRequest(deliveryRequestId);
        orderRepository.save(order);
    }

    /**
     * CONFIRMED → FULFILLED (terminal) — the direct fulfillment surface
     * (the merchant console's completion lever rides it through
     * {@link #fulfillForSeller}).
     *
     * <p><b>The delivery gates, in law order:</b> (1) a manually linked
     * delivery owns its order's completion while the link stands — the
     * primary-link refusal below; (2) CodeRabbit agent findings, row 12 —
     * a checkout-selected platform delivery owns completion through its
     * VERIFIED lifecycle regardless of the primary link, because the
     * buyer's own cancellation clears that link
     * ({@code DeliveryService.cancelForRequester} →
     * {@link #clearDeliveryRequest}) while the split aggregate keeps
     * flying: {@link #requireDirectFulfillableAggregate} reads the same
     * aggregate truth the cancellation guard and the multi-leg law read,
     * BEFORE any supported direct fulfillment changes the order or
     * commits inventory.
     */
    @Transactional
    @Observed(name = "order.fulfill")
    public Order fulfill(UUID orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order", orderId));
        if (order.getStatus() == OrderStatus.CONFIRMED && order.getDeliveryRequestId() != null) {
            throw new ConflictException("An order linked to an active delivery must be fulfilled through its delivery lifecycle");
        }
        requireStatus(order, OrderStatus.CONFIRMED, "fulfill");
        requireDirectFulfillableAggregate(order);
        // F-001 (adversarial review 2026-12-01): the seller's completion
        // lever must be gated on the payments module's own captured-money
        // fact — a bare CONFIRMED never proves the money moved. The same
        // PaymentIntentLookupPort proof the checkout delivery leg already
        // uses (row 41) is the single choke point; an unpaid or unprocessed
        // intent answers the house 409 BEFORE the stock commit and the
        // terminal FULFILLED transition. This closes the seller-first
        // sequence that could ship goods with no payment and leave the
        // order terminal when the payment later failed.
        //
        // F-001 follow-up (CodeRabbit full review, Major): the captured
        // read rides the intent row's PESSIMISTIC_WRITE lock — a
        // concurrent RMA refund's intent UPDATE serializes against this
        // check on the same row, so the refunded-mid-fulfillment race
        // cannot ship goods on returned money (the plain read could sail
        // past a refund committing between the check and the save; the
        // lock holds until THIS transaction commits, so the refund either
        // landed first — and this read answers the refunded truth — or
        // waits and lands on the FULFILLED order, the legitimate
        // fulfill-then-RMA flow).
        // F-001 follow-up (CodeRabbit review, Major): a ZERO-total order owes
        // no money — the payments module rejects a zero-amount intent by
        // design (PaymentsService.createOrderIntent: "An order intent
        // requires a positive amount"), so no capture can ever exist for it.
        // Two legitimate orders freeze an honest zero: the EXCHANGE
        // replacement (OrderReturnsService.complete — same seller, same
        // lines, ZERO payment, the buyer already paid the original) and a
        // fully discounted basket. Gating those on a capture that cannot
        // exist would pin their reserved stock behind a permanent 409 (the
        // seller could never ship the replacement). The gate — and its
        // locked read — applies exactly where there is money to capture.
        Long totalMinor = order.getTotalAmountMinor();
        boolean moneyToCapture = totalMinor != null && totalMinor > 0;
        if (moneyToCapture && !paymentIntentLookupPort.isOrderPaymentCapturedForUpdate(order.getId())) {
            throw new ConflictException("Order " + orderId
                    + " cannot be fulfilled before its payment is captured");
        }
        order.fulfill(Instant.now());
        if (order.isStockReserved()) {
            productStockPort.commit(productStockMapOf(order.getId()));
            productStockPort.commitVariants(variantStockMapOf(order.getId()));
            order.markStockReleased();
        }
        Order saved = orderRepository.save(order);
        eventPublisher.publishEvent(new OrderFulfilledEvent(order.getId(), order.getConsumerId()));
        return saved;
    }

    /**
     * PLACED/CONFIRMED → CANCELLED (terminal). The buyer's own escape hatch
     * (the controller route) and the machine's administrative one share the
     * same guarded edge.
     *
     * <p><b>Stage 6 (ADR-0002):</b> cancellation releases the placement's
     * stock reservation exactly once (the {@code stockReserved} flag), and
     * the money settles through the EXISTING engine — the
     * {@code OrderCancelledEvent} carries the edge to the payments module,
     * whose listener cancels the unpaid intent or fully refunds the
     * collected one (the booking-cancellation pattern verbatim; no refund
     * path is reimplemented here).
     */
    @Transactional
    @Observed(name = "order.cancel")
    public Order cancel(UUID orderId, String reason) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order", orderId));
        requireCancellable(order);
        return doCancel(order, reason);
    }

    /**
     * F-002 + the CodeRabbit review's TOCTOU Major: the unpaid-order sweep's
     * OWN cancel edge — the machine's full cancellation guards PLUS the
     * money fact re-read under the intent row's PESSIMISTIC_WRITE lock,
     * INSIDE this transaction (the one that already holds the order row).
     * The sweep's unlocked pre-read is a cheap optimization; a payment
     * settlement landing between the pre-read and this edge serializes on
     * the SAME intent row lock here:
     * <ul>
     *   <li>the settlement commits first → this re-read answers the settled
     *   truth → the 409 refusal BEFORE any state move, any stock release,
     *   or any event — a paid order is NEVER swept, whatever its
     *   state;</li>
     *   <li>this edge commits first → the settlement's intent UPDATE waits
     *   and lands on the CANCELLED order — the pre-existing late-capture
     *   flow the cancellation listener already settles (ADR-0002 Stage 6:
     *   cancel the unpaid intent, refund the collected one).</li>
     * </ul>
     * The lock order is the fulfill gate's own (order row → intent row), so
     * this edge introduces no lock-order cycle: the settlement's listener
     * locks the order row in its OWN later transaction, never intent-then-
     * order.
     */
    @Transactional
    @Observed(name = "order.cancel-unpaid-sweep")
    public Order cancelUnpaidForSweep(UUID orderId, String reason) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order", orderId));
        requireCancellable(order);
        if (paymentIntentLookupPort.isOrderPayableSettledForUpdate(orderId)) {
            throw new ConflictException("Order " + orderId
                    + " cannot be swept by the unpaid-order expiry — its payment settled");
        }
        // F-002 review (the CodeRabbit zero-replacement Major), the locked
        // edge's own defense-in-depth twin of the money re-read above: an
        // EXCHANGE's replacement order is born zero-total with NO payment
        // intent (its money never flows — the original order already paid),
        // so the payment gate can only ever answer "not settled" for it and
        // the sweep's unlocked pre-filter already excludes it — but the
        // decision of record stays HERE, inside the locked transaction,
        // never in the pre-read. The link is immutable truth (set in the
        // same transaction that created the replacement, never un-set), so
        // this check cannot race. The MANUAL cancellation edge keeps its
        // own policy unchanged — only the sweep answers this.
        if (orderReturnRepository.existsByReplacementOrderId(orderId)) {
            throw new ConflictException("Order " + orderId
                    + " cannot be swept by the unpaid-order expiry — it is an exchange's"
                    + " replacement order (zero-total by design, its lifecycle is the"
                    + " return's own)");
        }
        return doCancel(order, reason);
    }

    /**
     * The cancellation guards both edges share — the delivery lifecycle's
     * ownership (the primary link and the V224 multi-leg truth) and the
     * state machine's own window (PLACED/CONFIRMED only).
     */
    private void requireCancellable(Order order) {
        if (order.getDeliveryRequestId() != null) {
            throw new ConflictException("An order linked to an active delivery must be cancelled through its delivery lifecycle");
        }
        // The V224 multi-leg guard: a checkout-selected platform delivery
        // blocks the order's cancellation while ANY leg is in flight — the
        // primary link alone is not the whole truth when the order split
        // into several packages (a cancelled primary with live siblings
        // must not let the order — and its money — slip away).
        if (order.getFulfillmentMethod() == FulfillmentMethod.PLATFORM_DELIVERY
                && checkoutDeliveryPort.remainingActiveLegs(order.getId()) > 0) {
            throw new ConflictException("An order with an in-flight platform delivery cannot be cancelled — cancel its delivery legs first");
        }
        // CodeRabbit agent findings, row 13 (main export) — the delivered-goods
        // guard: a full cancellation releases ALL reserved inventory and
        // requests a FULL refund, so it must refuse whenever any package was
        // already physically delivered (the multi-leg opening: cancel the
        // uncollected primary AFTER a secondary package arrived, obtain the
        // full refund, keep the delivered goods). Only a partial-cancellation
        // operation — a separate future surface — may refund and release the
        // undelivered rest.
        if (order.getFulfillmentMethod() == FulfillmentMethod.PLATFORM_DELIVERY
                && checkoutDeliveryPort.deliveredLegs(order.getId()) > 0) {
            throw new ConflictException("An order with a delivered package cannot be fully cancelled"
                    + " — the delivered goods are already in the buyer's hands; a partial"
                    + " cancellation of the undelivered rest is required");
        }
        if (order.getStatus() != OrderStatus.PLACED && order.getStatus() != OrderStatus.CONFIRMED) {
            throw new ConflictException("Order " + order.getId() + " is " + order.getStatus()
                    + " — cancel is legal from PLACED or CONFIRMED only");
        }
    }

    /**
     * The shared cancellation core — the state move, the exactly-once stock
     * release (the {@code stockReserved} flag), and the event the payments
     * listener settles the money through (ADR-0002 Stage 6).
     */
    private Order doCancel(Order order, String reason) {
        order.cancel(reason, Instant.now());
        if (order.isStockReserved()) {
            productStockPort.release(productStockMapOf(order.getId()));
            productStockPort.releaseVariants(variantStockMapOf(order.getId()));
            order.markStockReleased();
        }
        Order saved = orderRepository.save(order);
        eventPublisher.publishEvent(new OrderCancelledEvent(
                order.getId(), order.getConsumerId(), reason));
        return saved;
    }

    /**
     * CodeRabbit agent findings, row 12 — the direct-fulfillment
     * aggregate gate. The only delivery guard {@link #fulfill} carried
     * was the order's PRIMARY delivery link — a link the buyer's own
     * cancellation clears ({@code DeliveryService.cancelForRequester} →
     * {@link #clearDeliveryRequest}) — so after cancelling the primary
     * leg the owning seller could fulfill a split platform-delivery
     * order while its SECONDARY legs were still in flight, bypassing
     * the delivery completion and its proof requirements. The aggregate
     * state is the same truth the cancellation guard and the multi-leg
     * law read ({@code CheckoutDeliveryPort} — "the count the
     * fulfillment and cancellation gates read"):
     *
     * <ul>
     *   <li>any leg still active → the verified delivery lifecycle owns
     *   completion (409 — no direct fulfillment changes the order or
     *   commits stock);</li>
     *   <li>every leg terminal and at least one delivered → the
     *   aggregate completed IN FACT — the exact condition the terminal
     *   reconciliation fulfills under, so the direct fulfillment is
     *   SUPPORTED (the row lock and the state machine make the seller's
     *   edge and the reconciliation edge one);</li>
     *   <li>every leg terminal and nothing delivered → no delivery
     *   ever completed: no direct fulfillment may write terminal state
     *   over undelivered goods (409) — the aggregate stays cancellable
     *   through the existing surface.</li>
     * </ul>
     *
     * <p>Non-platform orders (pickup, legacy, or a manually linked
     * delivery) keep the primary-link guard alone — their one delivery
     * IS the link.
     */
    private void requireDirectFulfillableAggregate(Order order) {
        if (order.getFulfillmentMethod() != FulfillmentMethod.PLATFORM_DELIVERY) {
            return;
        }
        if (checkoutDeliveryPort.remainingActiveLegs(order.getId()) > 0) {
            throw new ConflictException("An order with an in-flight platform delivery cannot be"
                    + " fulfilled directly — it completes through its delivery lifecycle");
        }
        if (checkoutDeliveryPort.deliveredLegs(order.getId()) == 0) {
            throw new ConflictException("A platform-delivery order with no delivered package cannot"
                    + " be fulfilled directly — nothing was delivered; the order stays cancellable");
        }
    }

    /**
     * Stage 6 (ADR-0002): the buyer's payment-intent surface — creates (or
     * idempotently returns) the order's intent through the EXISTING
     * payments engine ({@link OrderPaymentPort}; one intent per order, the
     * V184 partial-unique index as the second line of defense) and links
     * it to the machine. The total is the frozen lines' sum — the intent
     * carries exactly what the buyer agreed to at placement.
     *
     * <p><b>F-001 (adversarial review 2026-12-01):</b> the intent is legal
     * while the order is PLACED <em>or</em> CONFIRMED-but-unpaid. The old
     * PLACED-only guard let a seller-first confirmation close the payment
     * door forever (the buyer could never create the intent after the
     * merchant accepted); the payments engine's deterministic key still
     * makes the call idempotent, and a terminal order (FULFILLED or
     * CANCELLED) still refuses it. A captured payment closes the door on
     * this edge too (the "unpaid" the four documented places state — the
     * CodeRabbit F-001 follow-up): the money landed, there is nothing for
     * the buyer to open; the deeper captured-payment gate stays on the
     * fulfillment edge — merchant acceptance is not payment, so a
     * CONFIRMED order that is still unpaid keeps the door open.</p>
     *
     * <p><b>Round 13 (CodeRabbit, the refunded-door Minor):</b> the door's
     * read is the settled family ({@link PaymentIntentLookupPort#isOrderPayableSettled}),
     * not the strict SUCCEEDED-only capture check: a refunded (fully or
     * partially) order's money LANDED once — the door stays closed after a
     * refund too, or an admin-refunded CONFIRMED order would hand the
     * client a 201 returning the refunded intent instead of the honest
     * 409, re-opening the double-charge window this door exists to close.
     * The strict SUCCEEDED-only read stays EXACTLY where it belongs: the
     * fulfillment gate's locked captured-proof.</p>
     */
    @Transactional
    @Observed(name = "order.payment-intent")
    public PaymentIntentDetails requestPaymentIntent(UUID orderId, Authentication authentication) {
        Order order = getOrderForUser(orderId, authentication);
        if (order.getStatus() != OrderStatus.PLACED && order.getStatus() != OrderStatus.CONFIRMED) {
            throw new ConflictException("Order " + orderId + " is " + order.getStatus()
                    + " — a payment intent is legal while PLACED or CONFIRMED and unpaid");
        }
        if (paymentIntentLookupPort.isOrderPayableSettled(order.getId())) {
            // Round 13: the settled family — SUCCEEDED and the refunded
            // states that imply the money landed at least once. The strict
            // SUCCEEDED-only read stays on the fulfillment gate; this door
            // closes once ANY money landed, refund or not.
            throw new ConflictException("Order " + orderId + "'s payment has been collected"
                    + " — a payment intent is legal while the order is still unpaid");
        }
        PaymentIntentDetails details = orderPaymentPort.createForOrder(
                order.getId(), order.getConsumerId(), order.getTotalAmountMinor(), order.getCurrency());
        if (!details.paymentIntentId().equals(order.getPaymentIntentId())) {
            order.linkPaymentIntent(details.paymentIntentId());
            orderRepository.save(order);
        }
        return details;
    }

    /**
     * Stage 6 (ADR-0002): the settlement listener's write — the payment's
     * COMPLETED state auto-confirms the PLACED order (the booking's
     * auto-confirm pattern verbatim). Idempotent by the state guard: a
     * redelivered event for an already-CONFIRMED (or moved-past) order is
     * a logged no-op, never a 409 the retry would trap on.
     */
    @Transactional
    public void confirmFromPayment(java.util.UUID paymentIntentId) {
        orderRepository.findByPaymentIntentId(paymentIntentId)
                .filter(order -> order.getStatus() == OrderStatus.PLACED)
                .ifPresentOrElse(order -> confirm(order.getId()),
                        () -> {
                            // The honest no-op: the order moved past PLACED
                            // (or carries no such intent) — the machine's
                            // current state is already the newer truth.
                        });
    }

    /**
     * The frozen lines' product→quantity map, one hop, for the stock
     * seams — the PRODUCT-level lines only (ADR-0012: the variant lines
     * ride their own map beside it; an empty map is the port's no-op).
     */
    private java.util.Map<UUID, Integer> productStockMapOf(UUID orderId) {
        return ProductStockPort.StockLine.asMap(orderItemRepository.findByOrderId(orderId).stream()
                .filter(item -> item.getVariantId() == null)
                .map(item -> new ProductStockPort.StockLine(item.getProductId(), item.getQuantity()))
                .toList());
    }

    /**
     * ADR-0012 (the cart-integration slice): the frozen lines' VARIANT→quantity
     * map — the variant shelves' own release/commit carrier, the
     * product map's twin one hop away.
     */
    private java.util.Map<UUID, Integer> variantStockMapOf(UUID orderId) {
        return ProductStockPort.StockLine.asMap(orderItemRepository.findByOrderId(orderId).stream()
                .filter(item -> item.getVariantId() != null)
                .map(item -> new ProductStockPort.StockLine(item.getVariantId(), item.getQuantity()))
                .toList());
    }

    // ------------------------------------------------------------------
    // Reads (the privacy contract: the buyer or ADMIN, an honest 404 otherwise)
    // ------------------------------------------------------------------

    /**
     * The Phase-3 checkout preview: the buyer's active cart re-priced and
     * broken down EXACTLY as the placement would freeze it — one breakdown
     * per seller group (the primary group carries the voucher), with NO
     * write anywhere (no stock reservation, no redemption, no tombstone).
     * The buyer sees the commercial agreement before committing; the
     * placement re-computes at ITS instant (the frozen record is the
     * placement-instant agreement, never this preview).
     */
    @Transactional(readOnly = true)
    public List<PlacementPreview> previewPlacement(UUID consumerId, String voucherCode) {
        return previewPlacement(consumerId, voucherCode, null);
    }

    @Transactional(readOnly = true)
    public List<PlacementPreview> previewPlacement(UUID consumerId, String voucherCode,
                                                   FulfillmentSelection fulfillment) {
        // The same destination gate the placement runs BEFORE any fare
        // walk (the review's finding): an incomplete destination answers
        // the honest 400 here too — never the unboxing NPE of a null
        // coordinate reaching fareFor's double parameters as a 500.
        if (fulfillment != null && fulfillment.method() == FulfillmentMethod.PLATFORM_DELIVERY) {
            fulfillment.requireDestination();
        }
        Cart cart = cartRepository.findByConsumerIdAndStatus(consumerId, CartStatus.ACTIVE)
                .orElseThrow(() -> new ConflictException("No active cart to preview"));
        List<CartItem> lines = cartItemRepository.findByCartIdOrderByCreatedAtAscIdAsc(cart.getId());
        if (lines.isEmpty()) {
            throw new ConflictException("Cannot preview an order from an empty cart");
        }
        java.util.Map<UUID, Long> subtotals = new java.util.LinkedHashMap<>();
        java.util.Map<UUID, String> currencies = new java.util.LinkedHashMap<>();
        for (CartItem line : lines) {
            CommercialPricingPort.ResolvedUnitPrice resolved =
                    commercialPricingPort.resolveUnitPrice(line.getProductId(), line.getVariantId());
            if (!resolved.purchasable()) {
                throw new ConflictException("Cart line " + line.getId() + " is no longer "
                        + "purchasable — " + resolved.refusal());
            }
            subtotals.merge(resolved.providerId(), line.getQuantity() * resolved.priceMinor(),
                    Long::sum);
            currencies.putIfAbsent(resolved.providerId(), resolved.currency());
        }
        boolean primary = true;
        List<PlacementPreview> previews = new java.util.ArrayList<>(subtotals.size());
        for (java.util.Map.Entry<UUID, Long> group : subtotals.entrySet()) {
            String groupVoucher = primary ? voucherCode : null;
            String groupCurrency = currencies.get(group.getKey());
            // The V224 option beside the breakdown: a platform-delivery
            // selection previews EVERY seller group's fare (the honest
            // unserviceable option surfaces here — the buyer sees «no
            // platform delivery» before committing).
            var option = fulfillment != null
                    && fulfillment.method() == FulfillmentMethod.PLATFORM_DELIVERY
                    ? checkoutDeliveryPort.fareFor(group.getKey(),
                            fulfillment.destinationLatitude(), fulfillment.destinationLongitude())
                    : null;
            previews.add(new PlacementPreview(group.getKey(), groupCurrency,
                    commercialPricingPort.computeBreakdown(
                            consumerId, group.getValue(), groupCurrency, groupVoucher),
                    option));
            primary = false;
        }
        return previews;
    }

    /** One seller group's preview — the breakdown the placement would freeze. */
    public record PlacementPreview(UUID sellerId, String currency,
                                   CommercialPricingPort.CommercialBreakdown breakdown,
                                   com.marketplace.shared.api.CheckoutDeliveryPort.DeliveryFareOption deliveryOption) {
    }

    /**
     * The V224 checkout fulfillment selection — the buyer's placement
     * command: the method (PICKUP or PLATFORM_DELIVERY) and, for a platform
     * delivery, the destination snapshot (the address the platform delivers
     * to). The placement resolves every seller group's fare from the
     * destination INSIDE its transaction.
     */
    public record FulfillmentSelection(FulfillmentMethod method,
                                       String destinationAddress,
                                       Double destinationLatitude,
                                       Double destinationLongitude) {

        /** A platform delivery requires the whole destination snapshot. */
        void requireDestination() {
            if (method != FulfillmentMethod.PLATFORM_DELIVERY) {
                return;
            }
            if (destinationAddress == null || destinationAddress.isBlank()
                    || destinationLatitude == null || destinationLongitude == null
                    || destinationLatitude < -90 || destinationLatitude > 90
                    || destinationLongitude < -180 || destinationLongitude > 180) {
                throw new com.marketplace.shared.api.BadRequestException(
                        "A platform-delivery selection requires a complete destination "
                                + "(address, latitude, longitude)");
            }
        }
    }

    @Transactional(readOnly = true)
    public OrderDetail getOrderDetailForUser(UUID orderId, Authentication authentication) {
        Order order = requireOrder(orderId);
        UUID caller = currentUserProvider.getCurrentUserId(authentication);
        if (!order.getConsumerId().equals(caller) && !currentUserProvider.isAdmin(authentication)) {
            throw new ResourceNotFoundException("Order", orderId);
        }
        return new OrderDetail(order, orderItemRepository.findByOrderId(orderId));
    }

    /**
     * The buyer's cancel surface: privacy gate + the guarded edge + the
     * view assembly, chained for the HTTP boundary.
     */
    @Transactional
    public OrderDetail cancelForUser(UUID orderId, String reason, Authentication authentication) {
        Order order = getOrderForUser(orderId, authentication);
        Order cancelled = cancel(order.getId(), reason);
        return new OrderDetail(cancelled, orderItemRepository.findByOrderId(orderId));
    }

    @Transactional(readOnly = true)
    public Order getOrderForUser(UUID orderId, Authentication authentication) {
        Order order = requireOrder(orderId);
        UUID caller = currentUserProvider.getCurrentUserId(authentication);
        if (!order.getConsumerId().equals(caller) && !currentUserProvider.isAdmin(authentication)) {
            throw new ResourceNotFoundException("Order", orderId);
        }
        return order;
    }

    @Transactional(readOnly = true)
    public List<OrderItem> getOrderItems(UUID orderId) {
        return orderItemRepository.findByOrderId(orderId);
    }

    @Transactional(readOnly = true)
    public OrderDetail getOrderDetail(UUID orderId) {
        return new OrderDetail(requireOrder(orderId), orderItemRepository.findByOrderId(orderId));
    }

    @Transactional(readOnly = true)
    public Page<OrderDetail> listByConsumer(UUID consumerId, Pageable pageable, Authentication authentication) {
        UUID caller = currentUserProvider.getCurrentUserId(authentication);
        if (!consumerId.equals(caller) && !currentUserProvider.isAdmin(authentication)) {
            throw new ResourceNotFoundException("Order");
        }
        Page<Order> page = orderRepository.findByConsumerIdOrderByPlacedAtDescIdDesc(consumerId, pageable);
        if (page.isEmpty()) {
            return page.map(order -> new OrderDetail(order, List.of()));
        }
        // ONE items hop for the whole page, grouped per order — no N+1.
        java.util.Map<UUID, List<OrderItem>> byOrder = orderItemRepository
                .findByOrderIdIn(page.getContent().stream().map(Order::getId).toList())
                .stream()
                .collect(java.util.stream.Collectors.groupingBy(OrderItem::getOrderId));
        return page.map(order -> new OrderDetail(order,
                byOrder.getOrDefault(order.getId(), List.of())));
    }

    // ------------------------------------------------------------------
    // The merchant surface (the Saleor study's Phase-1 slice, PR #602 —
    // the C.7/M1 A-17 promise the buyer surface documented on day one)
    // ------------------------------------------------------------------

    /**
     * The seller's order detail: the same frozen snapshot the buyer reads,
     * scoped to the order's own seller (or ADMIN). The privacy contract is
     * the module's law verbatim — an honest 404 to anyone else, because
     * existence itself is private (the A-03 precedent; the buyer's
     * {@code getOrderDetailForUser} twin).
     */
    @Transactional(readOnly = true)
    public OrderDetail getOrderDetailForSeller(UUID orderId, Authentication authentication) {
        Order order = requireSellerOrder(orderId, authentication);
        return new OrderDetail(order, orderItemRepository.findByOrderId(orderId));
    }

    /**
     * The seller's sold-order history: the caller's own sales, newest-first
     * — the buyer's {@code listByConsumer(caller, ...)} twin. A caller with
     * no sales reads an honest empty page (a user who never sold carries
     * no rows — the same answer {@code listMine} gives a buyer without
     * orders).
     */
    @Transactional(readOnly = true)
    public Page<OrderDetail> listSoldByCaller(Authentication authentication, Pageable pageable) {
        UUID caller = currentUserProvider.getCurrentUserId(authentication);
        Page<Order> page = orderRepository.findBySellerIdOrderByPlacedAtDescIdDesc(caller, pageable);
        if (page.isEmpty()) {
            return page.map(order -> new OrderDetail(order, List.of()));
        }
        // ONE items hop for the whole page, grouped per order — no N+1
        // (the listByConsumer assembly verbatim).
        java.util.Map<UUID, List<OrderItem>> byOrder = orderItemRepository
                .findByOrderIdIn(page.getContent().stream().map(Order::getId).toList())
                .stream()
                .collect(java.util.stream.Collectors.groupingBy(OrderItem::getOrderId));
        return page.map(order -> new OrderDetail(order,
                byOrder.getOrDefault(order.getId(), List.of())));
    }

    /**
     * The merchant's acceptance edge: PLACED → CONFIRMED, guarded by the
     * seller scope, answering the machine's new state as the read-back
     * (the command's own body is the proof — the study's "post-command
     * read-back" requirement). The machine's {@link #confirm} edge and its
     * event stay the single load-bearing machinery.
     */
    @Transactional
    @Observed(name = "order.seller.confirm")
    public OrderDetail confirmForSeller(UUID orderId, Authentication authentication) {
        requireSellerOrder(orderId, authentication);
        Order confirmed = confirm(orderId);
        return new OrderDetail(confirmed, orderItemRepository.findByOrderId(orderId));
    }

    /**
     * The merchant's completion edge: CONFIRMED → FULFILLED (terminal) —
     * the stock's commit edge (ADR-0002) rides the machine's own
     * {@link #fulfill}; the guards are the seller scope and the
     * direct-fulfillment aggregate gate (CodeRabbit agent findings,
     * row 12 — a platform-delivery order completes through its verified
     * delivery lifecycle, never over in-flight or undelivered legs),
     * and the read-back is the command's own body.
     */
    @Transactional
    @Observed(name = "order.seller.fulfill")
    public OrderDetail fulfillForSeller(UUID orderId, Authentication authentication) {
        requireSellerOrder(orderId, authentication);
        Order fulfilled = fulfill(orderId);
        return new OrderDetail(fulfilled, orderItemRepository.findByOrderId(orderId));
    }

    /**
     * The merchant's administrative cancel: the same guarded machine edge
     * the buyer's escape hatch rides (PLACED/CONFIRMED → CANCELLED, stock
     * released once, money settled through the existing engine's
     * {@code OrderCancelledEvent}) — one edge, two authorized callers, the
     * seller scope deciding who.
     */
    @Transactional
    @Observed(name = "order.seller.cancel")
    public OrderDetail cancelForSeller(UUID orderId, String reason, Authentication authentication) {
        requireSellerOrder(orderId, authentication);
        Order cancelled = cancel(orderId, reason);
        return new OrderDetail(cancelled, orderItemRepository.findByOrderId(orderId));
    }

    /**
     * The seller-scope gate (the A1 convention — the
     * {@code verifyProviderOwnership} pattern the booking and reverse-review
     * surfaces established): {@code orders.seller_id} physically carries the
     * provider's {@code users.id} (the placement copied catalog's
     * {@code Product.providerId} — the A1 space), so the ruling is read
     * from the row itself and compared directly against the caller's user
     * id — NO profile resolution. A legacy order with no seller (V184:
     * {@code seller_id} is nullable for rows that predate the invariant)
     * has no seller to authorize: ADMIN only. Anyone else reads the
     * module's honest 404 — existence itself is private.
     */
    private Order requireSellerOrder(UUID orderId, Authentication authentication) {
        Order order = requireOrder(orderId);
        UUID caller = currentUserProvider.getCurrentUserId(authentication);
        boolean seller = order.getSellerId() != null && order.getSellerId().equals(caller);
        if (!seller && !currentUserProvider.isAdmin(authentication)) {
            throw new ResourceNotFoundException("Order", orderId);
        }
        return order;
    }

    private Order requireOrder(UUID orderId) {
        return orderRepository.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order", orderId));
    }

    private void requireStatus(Order order, OrderStatus expected, String transition) {
        if (order.getStatus() != expected) {
            throw new ConflictException("Order " + order.getId() + " is " + order.getStatus()
                    + " — " + transition + " is legal from " + expected + " only");
        }
    }
}
