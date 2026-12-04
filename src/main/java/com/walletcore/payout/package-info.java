@ApplicationModule(allowedDependencies = {"wallet::domain", "wallet::application", "ledger::domain", "ledger::application", "outbox::application"})
package com.walletcore.payout;

import org.springframework.modulith.ApplicationModule;
