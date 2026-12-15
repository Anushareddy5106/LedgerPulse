package com.ledgerpulse.core.application;

import com.ledgerpulse.core.domain.Direction;
import java.time.Instant;
import java.util.UUID;

/** A single append-only posting on an account. */
public record LedgerEntryResponse(
    UUID transactionId, Direction direction, long amount, Instant createdAt) {}
