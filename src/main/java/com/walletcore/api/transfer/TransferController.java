package com.walletcore.api.transfer;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.walletcore.wallet.application.Wallets;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/v1/transfers")
class TransferController {

    private final Wallets wallets;

    TransferController(Wallets wallets) {
        this.wallets = wallets;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    TransactionResponse transfer(@Valid @RequestBody TransferRequest request) {
        return new TransactionResponse(
                wallets.transfer(request.sourceWalletId(), request.destinationWalletId(), request.toMoney()));
    }
}
