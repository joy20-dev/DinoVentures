package com.dinoventures.wallet.controller;

import com.dinoventures.wallet.dto.BalanceResponse;
import com.dinoventures.wallet.dto.TransactionRequest;
import com.dinoventures.wallet.dto.TransactionResponse;
import com.dinoventures.wallet.exception.IdempotencyKeyMissingException;
import com.dinoventures.wallet.service.WalletService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@Slf4j
public class WalletController {
    
    private final WalletService walletService;
    
    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    
    /**
     * GET /api/v1/wallets/{userId}/balance?asset=Gold Coins
     */
    @GetMapping("/wallets/{userId}/balance")
    public ResponseEntity<BalanceResponse> getBalance(
            @PathVariable UUID userId,
            @RequestParam String asset) {
        
        log.info("GET /wallets/{}/balance?asset={}", userId, asset);
        BalanceResponse response = walletService.getBalance(userId, asset);
        return ResponseEntity.ok(response);
    }
    
    /**
     * POST /api/v1/transactions/topup
     */
    @PostMapping("/transactions/topup")
    public ResponseEntity<TransactionResponse> topup(
            @RequestHeader(IDEMPOTENCY_KEY_HEADER) String idempotencyKey,
            @Valid @RequestBody TransactionRequest request) {
        
        validateIdempotencyKey(idempotencyKey);
        log.info("POST /transactions/topup with idempotency key: {}", idempotencyKey);
        
        TransactionResponse response = walletService.topup(request, idempotencyKey);
        return ResponseEntity.ok(response);
    }
    
    /**
     * POST /api/v1/transactions/bonus
     */
    @PostMapping("/transactions/bonus")
    public ResponseEntity<TransactionResponse> bonus(
            @RequestHeader(IDEMPOTENCY_KEY_HEADER) String idempotencyKey,
            @Valid @RequestBody TransactionRequest request) {
        
        validateIdempotencyKey(idempotencyKey);
        log.info("POST /transactions/bonus with idempotency key: {}", idempotencyKey);
        
        TransactionResponse response = walletService.bonus(request, idempotencyKey);
        return ResponseEntity.ok(response);
    }
    
    /**
     * POST /api/v1/transactions/purchase
     */
    @PostMapping("/transactions/purchase")
    public ResponseEntity<TransactionResponse> purchase(
            @RequestHeader(IDEMPOTENCY_KEY_HEADER) String idempotencyKey,
            @Valid @RequestBody TransactionRequest request) {
        
        validateIdempotencyKey(idempotencyKey);
        log.info("POST /transactions/purchase with idempotency key: {}", idempotencyKey);
        
        TransactionResponse response = walletService.purchase(request, idempotencyKey);
        return ResponseEntity.ok(response);
    }
    
    private void validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.trim().isEmpty()) {
            throw new IdempotencyKeyMissingException("Idempotency-Key header is required");
        }
    }
}
