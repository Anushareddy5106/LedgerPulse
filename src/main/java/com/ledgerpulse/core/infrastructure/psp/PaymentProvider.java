package com.ledgerpulse.core.infrastructure.psp;

import com.ledgerpulse.core.domain.Payment;

/** Abstraction over an external payment provider, so the saga is provider-agnostic. */
public interface PaymentProvider {

  AuthorizationResult authorize(Payment payment);
}
