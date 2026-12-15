package com.ledgerpulse.core.domain;

/** The kind of ledger transaction. */
public enum TransactionType {
  PAYMENT,
  REFUND,
  REVERSAL,
  FEE
}
