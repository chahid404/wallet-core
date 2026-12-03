@ApplicationModule(allowedDependencies = {"wallet::domain", "wallet::application", "ledger::domain", "idempotency::domain",
        "idempotency::application"})
package com.walletcore.api;

import org.springframework.modulith.ApplicationModule;
