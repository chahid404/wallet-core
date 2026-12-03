package com.walletcore.api.wallet;

import java.util.Currency;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.walletcore.api.money.MoneyRequest;
import com.walletcore.api.statement.StatementCursor;
import com.walletcore.api.statement.StatementResponse;
import com.walletcore.api.transfer.TransactionResponse;
import com.walletcore.wallet.application.Wallets;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

@RestController
@RequestMapping("/v1/wallets")
class WalletController {

    private final Wallets wallets;

    WalletController(Wallets wallets) {
        this.wallets = wallets;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    WalletResponse create(@Valid @RequestBody CreateWalletRequest request) {
        return WalletResponse.from(wallets.create(request.ownerRef(), Currency.getInstance(request.currency())));
    }

    @GetMapping("/{id}")
    WalletResponse get(@PathVariable UUID id) {
        return WalletResponse.from(wallets.get(id));
    }

    @PostMapping("/{id}/top-ups")
    @ResponseStatus(HttpStatus.CREATED)
    TransactionResponse topUp(@PathVariable UUID id, @Valid @RequestBody MoneyRequest request) {
        return new TransactionResponse(wallets.topUp(id, request.toMoney()));
    }

    @GetMapping("/{id}/statement")
    StatementResponse statement(@PathVariable UUID id,
                                @RequestParam(required = false) String cursor,
                                @RequestParam(defaultValue = "20") @Min(Wallets.MIN_STATEMENT_PAGE_SIZE) @Max(Wallets.MAX_STATEMENT_PAGE_SIZE) int limit) {
        Long beforeEntryId = cursor == null ? null : StatementCursor.parse(cursor).beforeEntryId();
        return StatementResponse.from(wallets.statement(id, beforeEntryId, limit));
    }
}
