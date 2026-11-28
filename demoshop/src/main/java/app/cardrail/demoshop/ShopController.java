package app.cardrail.demoshop;

import app.cardrail.common.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What a shop's own server does: at checkout, the browser gives it a card token from Railpay's hosted form, and it
 * asks Railpay to take the payment with its secret key. It never sees the card number. Railpay tells it what
 * happens afterwards by signed webhooks, which it checks before believing.
 */
@RestController
class ShopController {

    @ConfigurationProperties("demoshop")
    record ShopProperties(String gatewayUrl, String secretKey, String publishableKey, String webhookSecret) {}

    record Product(String id, String name, long priceCents) {}

    /** Prices chosen to show outcomes: the $5 test card can buy a sticker or a mug, and nothing dearer. */
    static final List<Product> PRODUCTS = List.of(
            new Product("sticker", "Rail sticker", 300),
            new Product("mug", "Enamel mug", 450),
            new Product("tee", "Railway tee", 1999),
            new Product("lamp", "Signal lamp", 8900),
            new Product("map", "Framed route map", 25000));

    /** Webhooks older than this are refused: a delivery someone captured can't be replayed later. */
    static final Duration WEBHOOK_TOLERANCE = Duration.ofMinutes(5);

    private final ShopProperties props;
    private final ObjectMapper json;
    private final RestClient railpay;
    private final Deque<JsonNode> received = new ArrayDeque<>();
    private final Map<String, Boolean> seenEventIds = boundedMap(2_000);
    private final Map<String, PaymentState> paymentEffects = boundedMap(1_000);
    private final Map<String, DisputeState> disputeEffects = boundedMap(1_000);
    private final Map<String, Boolean> seenPayouts = boundedMap(1_000);

    record PaymentEffect(String paymentId, String status, long capturedCents, long refundedCents, int appliedEvents) {}

    record DisputeEffect(String disputeId, String status, int appliedEvents) {}

    private static final class PaymentState {
        String status = "pending";
        long capturedCents;
        boolean captureApplied;
        long refundedCents;
        final Set<String> appliedRefundIds = new HashSet<>();
        int appliedEvents;
    }

    private static final class DisputeState {
        String status = "unknown";
        int appliedEvents;
    }

    private static <V> Map<String, V> boundedMap(int maxEntries) {
        return new LinkedHashMap<>(64, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > maxEntries;
            }
        };
    }

    ShopController(ShopProperties props, ObjectMapper json) {
        this.props = props;
        this.json = json;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(15));
        this.railpay = RestClient.builder().baseUrl(props.gatewayUrl()).requestFactory(factory)
                .defaultHeader("Authorization", "Bearer " + props.secretKey()).build();
    }

    record Config(String publishableKey, List<Product> products) {}

    @GetMapping("/shop/v1/config")
    Config config() {
        return new Config(props.publishableKey(), PRODUCTS);
    }

    record Checkout(@NotBlank String product, @Min(1) @Max(5) int quantity, @NotBlank String token,
                    @Pattern(regexp = "[A-Za-z0-9-]{8,64}") String orderId) {}

    /** Takes payment for an order, captured at once. The order id is the idempotency key, so a double click never pays twice. */
    @PostMapping("/shop/v1/checkout")
    JsonNode checkout(@Valid @RequestBody Checkout c) {
        Product product = PRODUCTS.stream().filter(p -> p.id().equals(c.product())).findFirst()
                .orElseThrow(() -> ApiException.invalid("unknown_product", "the shop doesn't sell that"));
        return call(() -> railpay.post().uri("/v3/payments").header("Idempotency-Key", "demoshop-" + c.orderId())
                .body(Map.of("amount", product.priceCents() * c.quantity(), "currency", "usd", "source", c.token(),
                        "description", c.quantity() + " x " + product.name(), "capture", true))
                .retrieve().body(JsonNode.class));
    }

    /**
     * The shopper confirmed with their bank (step-up): ask Railpay to finish the payment. Railpay checks with the bank
     * itself; the shop only says "they're done". Safe to repeat.
     */
    @PostMapping("/shop/v1/payments/{id}/confirm")
    JsonNode confirm(@PathVariable @Pattern(regexp = "pay_[A-Za-z0-9]+") String id) {
        return call(() -> railpay.post().uri("/v3/payments/{id}/confirm", id).retrieve().body(JsonNode.class));
    }

    /** The shop's recent payments, as Railpay has them: the shop's own view of its takings. */
    @GetMapping("/shop/v1/payments")
    JsonNode payments() {
        return call(() -> railpay.get().uri("/v3/payments?limit=20").retrieve().body(JsonNode.class));
    }

    record RefundRequest(@Min(1) Long amount, @Pattern(regexp = "[A-Za-z0-9-]{8,64}") String requestId) {}

    /** Gives money back for a payment. The request id makes a double click harmless. */
    @PostMapping("/shop/v1/payments/{id}/refund")
    JsonNode refund(@PathVariable @Pattern(regexp = "pay_[A-Za-z0-9]+") String id, @Valid @RequestBody RefundRequest r) {
        return call(() -> railpay.post().uri("/v2/payments/{id}/refunds", id).header("Idempotency-Key", "demoshop-" + r.requestId())
                .body(r.amount() == null ? Map.of() : Map.of("amount", r.amount())).retrieve().body(JsonNode.class));
    }

    /** Chargebacks against the shop's payments. */
    @GetMapping("/shop/v1/disputes")
    JsonNode disputes() {
        return call(() -> railpay.get().uri("/v2/disputes").retrieve().body(JsonNode.class));
    }

    record DisputeAnswer(@NotBlank @jakarta.validation.constraints.Size(max = 2000) String evidence) {}

    /** The shop answers a chargeback with its evidence. */
    @PostMapping("/shop/v1/disputes/{id}/evidence")
    JsonNode answer(@PathVariable @Pattern(regexp = "dsp_[A-Za-z0-9]+") String id, @Valid @RequestBody DisputeAnswer a) {
        return call(() -> railpay.post().uri("/v2/disputes/{id}/evidence", id).body(Map.of("evidence", a.evidence()))
                .retrieve().body(JsonNode.class));
    }

    /** The shop accepts a chargeback. */
    @PostMapping("/shop/v1/disputes/{id}/accept")
    JsonNode accept(@PathVariable @Pattern(regexp = "dsp_[A-Za-z0-9]+") String id) {
        return call(() -> railpay.post().uri("/v2/disputes/{id}/accept", id).retrieve().body(JsonNode.class));
    }

    /** What Railpay paid the shop. */
    @GetMapping("/shop/v1/payouts")
    JsonNode payouts() {
        return call(() -> railpay.get().uri("/v2/payouts").retrieve().body(JsonNode.class));
    }

    /** Railpay's webhooks. Believed only with a valid, recent signature, with idempotent and order-safe state updates. */
    @PostMapping("/shop/v1/webhooks")
    ResponseEntity<Void> webhook(@RequestHeader(value = "Railpay-Signature", required = false) String signature,
                                 @RequestBody String body) throws IOException {
        if (!verified(signature, body, Instant.now())) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        JsonNode event = json.readTree(body);
        String eventId = event.path("id").asText("");
        synchronized (received) {
            if (!eventId.isEmpty() && seenEventIds.containsKey(eventId)) {
                return ResponseEntity.ok().build();
            }
            if (!eventId.isEmpty()) {
                seenEventIds.put(eventId, Boolean.TRUE);
            }
            received.addFirst(event);
            while (received.size() > 50) {
                received.removeLast();
            }
            applyEffect(event);
        }
        return ResponseEntity.ok().build();
    }

    /** What Railpay has told the shop, newest first. */
    @GetMapping("/shop/v1/webhooks")
    List<JsonNode> webhooks() {
        synchronized (received) {
            return List.copyOf(received);
        }
    }

    @GetMapping("/shop/v1/webhook-effects/{paymentId}")
    PaymentEffect webhookEffect(@PathVariable String paymentId) {
        synchronized (received) {
            PaymentState state = paymentEffects.get(paymentId);
            if (state == null) {
                throw ApiException.notFound("payment effect " + paymentId);
            }
            return new PaymentEffect(paymentId, state.status, state.capturedCents, state.refundedCents, state.appliedEvents);
        }
    }

    @GetMapping("/shop/v1/dispute-effects/{disputeId}")
    DisputeEffect disputeEffect(@PathVariable String disputeId) {
        synchronized (received) {
            DisputeState state = disputeEffects.get(disputeId);
            if (state == null) {
                throw ApiException.notFound("dispute effect " + disputeId);
            }
            return new DisputeEffect(disputeId, state.status, state.appliedEvents);
        }
    }

    private void applyEffect(JsonNode event) {
        String type = event.path("type").asText("");
        JsonNode data = event.path("data");
        switch (type) {
            case "payment.authorised", "payment.captured", "payment.declined", "payment.voided", "payment.reversed" -> {
                String paymentId = data.path("id").asText("");
                if (paymentId.isEmpty()) return;
                PaymentState state = paymentEffects.computeIfAbsent(paymentId, k -> new PaymentState());
                String next = type.substring("payment.".length());
                if (paymentRank(next) > paymentRank(state.status)) {
                    state.status = next;
                    if (!"captured".equals(next)) {
                        state.appliedEvents++;
                    }
                }
                if ("payment.captured".equals(type) && !state.captureApplied) {
                    long captured = data.hasNonNull("amountCaptured") ? data.path("amountCaptured").asLong() : data.path("amount").asLong(0);
                    state.capturedCents = captured;
                    state.captureApplied = true;
                    state.appliedEvents++;
                }
            }
            case "refund.succeeded" -> {
                String paymentId = data.path("payment").asText("");
                String refundId = data.path("id").asText("");
                if (paymentId.isEmpty() || refundId.isEmpty()) return;
                PaymentState state = paymentEffects.computeIfAbsent(paymentId, k -> new PaymentState());
                if (state.appliedRefundIds.add(refundId)) {
                    state.refundedCents += data.path("amount").asLong(0);
                    state.appliedEvents++;
                }
            }
            case "dispute.created", "dispute.won", "dispute.lost" -> {
                String disputeId = data.path("id").asText("");
                if (disputeId.isEmpty()) return;
                DisputeState state = disputeEffects.computeIfAbsent(disputeId, k -> new DisputeState());
                String next = switch (type) {
                    case "dispute.created" -> "needs_response";
                    case "dispute.won" -> "won";
                    default -> "lost";
                };
                if (disputeRank(next) > disputeRank(state.status)) {
                    state.status = next;
                    state.appliedEvents++;
                }
            }
            case "payout.paid" -> {
                String payoutId = data.path("id").asText("");
                if (!payoutId.isEmpty()) {
                    seenPayouts.putIfAbsent(payoutId, Boolean.TRUE);
                }
            }
            default -> { }
        }
    }

    private static int paymentRank(String status) {
        return switch (status) {
            case "authorised" -> 1;
            case "captured", "declined", "voided", "reversed" -> 2;
            default -> 0;
        };
    }

    private static int disputeRank(String status) {
        return switch (status) {
            case "needs_response" -> 1;
            case "won", "lost" -> 2;
            default -> 0;
        };
    }

    boolean verified(String header, String body, Instant now) {
        if (header == null || props.webhookSecret() == null || props.webhookSecret().isBlank()) {
            return false;
        }
        long t = -1;
        String v1 = null;
        for (String part : header.split(",")) {
            if (part.startsWith("t=")) {
                try {
                    t = Long.parseLong(part.substring(2));
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if (part.startsWith("v1=")) {
                v1 = part.substring(3);
            }
        }
        if (t < 0 || v1 == null || Math.abs(now.getEpochSecond() - t) > WEBHOOK_TOLERANCE.toSeconds()) {
            return false;
        }
        String expected = hmac(props.webhookSecret(), t + "." + body);
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), v1.getBytes(StandardCharsets.US_ASCII));
    }

    static String hmac(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode call(Supplier<JsonNode> request) {
        try {
            return request.get();
        } catch (HttpStatusCodeException e) {
            HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
            JsonNode problem = e.getResponseBodyAs(JsonNode.class);
            String detail = problem != null && problem.has("detail") ? problem.get("detail").asText() : "the payment couldn't be made";
            String code = problem != null && problem.has("code") ? problem.get("code").asText() : "payment_failed";
            throw new ApiException(status != null && status.is4xxClientError() ? HttpStatus.UNPROCESSABLE_ENTITY : HttpStatus.BAD_GATEWAY,
                    code, detail);
        } catch (RestClientException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "railpay_unreachable", "the shop couldn't reach Railpay; try again");
        }
    }
}
