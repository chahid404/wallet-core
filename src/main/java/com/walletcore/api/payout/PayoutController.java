package com.walletcore.api.payout;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.walletcore.payout.application.Payouts;

import jakarta.validation.Valid;

@RestController
class PayoutController {

    private final Payouts payouts;

    PayoutController(Payouts payouts) {
        this.payouts = payouts;
    }

    @PostMapping("/v1/payouts")
    @ResponseStatus(HttpStatus.ACCEPTED)
    PayoutResponse request(@Valid @RequestBody PayoutRequest request) {
        return PayoutResponse.from(payouts.request(request.walletId(), request.toMoney(), request.destination()));
    }

    @GetMapping("/v1/payouts/{payoutId}")
    PayoutResponse get(@PathVariable UUID payoutId) {
        return PayoutResponse.from(payouts.get(payoutId));
    }

    @PostMapping("/v1/payouts/{payoutId}/reversal")
    PayoutResponse reverse(@PathVariable UUID payoutId) {
        return PayoutResponse.from(payouts.reverse(payoutId));
    }
}
