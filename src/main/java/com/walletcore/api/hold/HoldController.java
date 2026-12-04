package com.walletcore.api.hold;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.walletcore.api.money.MoneyRequest;
import com.walletcore.wallet.application.Holds;

import jakarta.validation.Valid;

@RestController
class HoldController {

    private final Holds holds;

    HoldController(Holds holds) {
        this.holds = holds;
    }

    @PostMapping("/v1/wallets/{walletId}/holds")
    @ResponseStatus(HttpStatus.CREATED)
    HoldResponse authorize(@PathVariable UUID walletId, @Valid @RequestBody MoneyRequest request) {
        return HoldResponse.from(holds.authorize(walletId, request.toMoney()));
    }

    @GetMapping("/v1/holds/{holdId}")
    HoldResponse get(@PathVariable UUID holdId) {
        return HoldResponse.from(holds.get(holdId));
    }

    @PostMapping("/v1/holds/{holdId}/capture")
    HoldResponse capture(@PathVariable UUID holdId, @Valid @RequestBody MoneyRequest request) {
        return HoldResponse.from(holds.capture(holdId, request.toMoney()));
    }

    @PostMapping("/v1/holds/{holdId}/release")
    HoldResponse release(@PathVariable UUID holdId) {
        return HoldResponse.from(holds.release(holdId));
    }
}
