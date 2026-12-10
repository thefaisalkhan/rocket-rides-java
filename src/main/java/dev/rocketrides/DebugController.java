package dev.rocketrides;

import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Demo-only controls: inject a crash or a Stripe failure, and inspect the fake Stripe.
 * Off unless rides.debug-endpoints=true. Never enable on a public deployment.
 */
@RestController
@ConditionalOnProperty(name = "rides.debug-endpoints", havingValue = "true")
public class DebugController {
    private final FaultInjector faults;
    private final FakeStripeClient stripe;

    public DebugController(FaultInjector faults, FakeStripeClient stripe) {
        this.faults = faults;
        this.stripe = stripe;
    }

    /** point: after_ride_created | after_stripe_charge | after_charge_recorded */
    @PostMapping("/debug/crash")
    public Map<String, String> crash(@RequestParam String point) {
        faults.arm(point);
        return Map.of("armed", point);
    }

    /** mode: decline | down */
    @PostMapping("/debug/stripe")
    public Map<String, String> stripe(@RequestParam String mode) {
        if ("decline".equals(mode)) stripe.declineNext(); else stripe.unavailableNext();
        return Map.of("next_charge", mode);
    }

    @GetMapping("/debug/stripe")
    public Map<String, Integer> stripeState() {
        return Map.of("charges_at_stripe", stripe.chargeCount(), "stripe_api_calls", stripe.apiCalls());
    }
}
