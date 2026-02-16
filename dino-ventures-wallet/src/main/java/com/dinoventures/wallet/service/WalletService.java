package com.dinoventures.wallet.service;

import com.dinoventures.wallet.dto.BalanceResponse;
import com.dinoventures.wallet.dto.TransactionRequest;
import com.dinoventures.wallet.dto.TransactionResponse;
import com.dinoventures.wallet.entity.*;
import com.dinoventures.wallet.exception.InsufficientFundsException;
import com.dinoventures.wallet.exception.ResourceNotFoundException;
import com.dinoventures.wallet.repository.AssetTypeRepository;
import com.dinoventures.wallet.repository.LedgerEntryRepository;
import com.dinoventures.wallet.repository.TransactionRepository;
import com.dinoventures.wallet.repository.WalletRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class WalletService {
    
    private final WalletRepository walletRepository;
    private final TransactionRepository transactionRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final AssetTypeRepository assetTypeRepository;
    
    /**
     * Get user wallet balance for a specific asset
     */
    public BalanceResponse getBalance(UUID userId, String asset) {
        Wallet wallet = walletRepository.findByUserIdAndAssetName(userId, asset)
            .orElseThrow(() -> new ResourceNotFoundException(
                String.format("Wallet not found for user %s and asset %s", userId, asset)));
        
        Long balance = walletRepository.calculateBalance(wallet.getId());
        
        return BalanceResponse.builder()
            .userId(userId)
            .asset(asset)
            .balance(balance != null ? balance : 0L)
            .build();
    }
    
    /**
     * Top up user wallet from treasury
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ, timeout = 10)
    public TransactionResponse topup(TransactionRequest request, String idempotencyKey) {
        log.info("Processing topup: userId={}, asset={}, amount={}, idempotencyKey={}", 
            request.getUserId(), request.getAsset(), request.getAmount(), idempotencyKey);
        
        return executeTransaction(
            TransactionType.TOPUP,
            request,
            idempotencyKey,
            (userWallet, assetName) -> {
                // TOPUP: Debit Treasury, Credit User
                Wallet treasuryWallet = getSystemWallet(assetName, 0); // First wallet = Treasury
                return new WalletPair(treasuryWallet.getId(), userWallet.getId());
            }
        );
    }
    
    /**
     * Give bonus to user from bonus pool
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ, timeout = 10)
    public TransactionResponse bonus(TransactionRequest request, String idempotencyKey) {
        log.info("Processing bonus: userId={}, asset={}, amount={}, idempotencyKey={}", 
            request.getUserId(), request.getAsset(), request.getAmount(), idempotencyKey);
        
        return executeTransaction(
            TransactionType.BONUS,
            request,
            idempotencyKey,
            (userWallet, assetName) -> {
                // BONUS: Debit Bonus Pool, Credit User
                Wallet bonusPoolWallet = getSystemWallet(assetName, 1); // Second wallet = Bonus Pool
                return new WalletPair(bonusPoolWallet.getId(), userWallet.getId());
            }
        );
    }
    
    /**
     * Process purchase - deduct from user wallet
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ, timeout = 10)
    public TransactionResponse purchase(TransactionRequest request, String idempotencyKey) {
        log.info("Processing purchase: userId={}, asset={}, amount={}, idempotencyKey={}", 
            request.getUserId(), request.getAsset(), request.getAmount(), idempotencyKey);
        
        return executeTransaction(
            TransactionType.PURCHASE,
            request,
            idempotencyKey,
            (userWallet, assetName) -> {
                // PURCHASE: Debit User, Credit Revenue
                Wallet revenueWallet = getSystemWallet(assetName, 2); // Third wallet = Revenue
                
                // Check sufficient funds BEFORE locking
                Long currentBalance = walletRepository.calculateBalance(userWallet.getId());
                if (currentBalance < request.getAmount()) {
                    throw new InsufficientFundsException(
                        String.format("Insufficient funds. Current balance: %d, Required: %d", 
                            currentBalance, request.getAmount()));
                }
                
                return new WalletPair(userWallet.getId(), revenueWallet.getId());
            }
        );
    }
    
    /**
     * Core transaction execution with double-entry ledger
     */
    private TransactionResponse executeTransaction(
            TransactionType type,
            TransactionRequest request,
            String idempotencyKey,
            WalletResolver walletResolver) {
        
        // Check for existing transaction (idempotency)
        Optional<Transaction> existingTx = transactionRepository.findByIdempotencyKey(idempotencyKey);
        if (existingTx.isPresent()) {
            log.info("Transaction already exists for idempotency key: {}", idempotencyKey);
            return buildResponse(existingTx.get(), request);
        }
        
        // Verify asset type exists
        AssetType assetType = assetTypeRepository.findByName(request.getAsset())
            .orElseThrow(() -> new ResourceNotFoundException(
                "Asset type not found: " + request.getAsset()));
        
        // Get or create user wallet
        Wallet userWallet = walletRepository.findByUserIdAndAssetName(
                request.getUserId(), request.getAsset())
            .orElseGet(() -> createUserWallet(request.getUserId(), assetType.getId()));
        
        // Resolve which wallets to debit/credit
        WalletPair walletPair = walletResolver.resolve(userWallet, request.getAsset());
        
        // Lock wallets in deterministic order (sorted by ID) to prevent deadlocks
        List<UUID> sortedWalletIds = Arrays.asList(walletPair.debitWalletId, walletPair.creditWalletId);
        sortedWalletIds.sort(UUID::compareTo);
        
        List<Wallet> lockedWallets = walletRepository.lockWalletsForUpdate(sortedWalletIds);
        log.debug("Locked {} wallets for update", lockedWallets.size());
        
        // Create transaction record
        Transaction transaction = new Transaction();
        transaction.setType(type);
        transaction.setIdempotencyKey(idempotencyKey);
        transaction.setStatus(TransactionStatus.PENDING);
        transaction = transactionRepository.save(transaction);
        
        // Create double-entry ledger entries
        LedgerEntry debitEntry = new LedgerEntry();
        debitEntry.setTransactionId(transaction.getId());
        debitEntry.setWalletId(walletPair.debitWalletId);
        debitEntry.setType(LedgerEntryType.DEBIT);
        debitEntry.setAmount(request.getAmount());
        ledgerEntryRepository.save(debitEntry);
        
        LedgerEntry creditEntry = new LedgerEntry();
        creditEntry.setTransactionId(transaction.getId());
        creditEntry.setWalletId(walletPair.creditWalletId);
        creditEntry.setType(LedgerEntryType.CREDIT);
        creditEntry.setAmount(request.getAmount());
        ledgerEntryRepository.save(creditEntry);
        
        // Mark transaction as successful
        transaction.setStatus(TransactionStatus.SUCCESS);
        transaction = transactionRepository.save(transaction);
        
        log.info("Transaction completed successfully: id={}, type={}, amount={}", 
            transaction.getId(), type, request.getAmount());
        
        return buildResponse(transaction, request);
    }
    
    private Wallet createUserWallet(UUID userId, UUID assetTypeId) {
        Wallet wallet = new Wallet();
        wallet.setUserId(userId);
        wallet.setAssetTypeId(assetTypeId);
        return walletRepository.save(wallet);
    }
    
    private Wallet getSystemWallet(String assetName, int index) {
        List<Wallet> systemWallets = walletRepository.findSystemWalletsByAssetName(assetName);
        
        if (systemWallets.size() <= index) {
            throw new ResourceNotFoundException(
                String.format("System wallet not found for asset %s at index %d", assetName, index));
        }
        
        return systemWallets.get(index);
    }
    
    private TransactionResponse buildResponse(Transaction transaction, TransactionRequest request) {
        return TransactionResponse.builder()
            .transactionId(transaction.getId())
            .status(transaction.getStatus().name())
            .type(transaction.getType().name())
            .userId(request.getUserId())
            .asset(request.getAsset())
            .amount(request.getAmount())
            .createdAt(transaction.getCreatedAt())
            .build();
    }
    
    @FunctionalInterface
    private interface WalletResolver {
        WalletPair resolve(Wallet userWallet, String assetName);
    }
    
    private static class WalletPair {
        final UUID debitWalletId;
        final UUID creditWalletId;
        
        WalletPair(UUID debitWalletId, UUID creditWalletId) {
            this.debitWalletId = debitWalletId;
            this.creditWalletId = creditWalletId;
        }
    }
}
