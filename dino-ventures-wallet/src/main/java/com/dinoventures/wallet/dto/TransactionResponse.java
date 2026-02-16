package com.dinoventures.wallet.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TransactionResponse {
    private UUID transactionId;
    private String status;
    private String type;
    private UUID userId;
    private String asset;
    private Long amount;
    private LocalDateTime createdAt;
}
