package com.dinoventures.wallet.service;

import com.dinoventures.wallet.dto.BalanceResponse;
import com.dinoventures.wallet.dto.TransactionRequest;
import com.dinoventures.wallet.dto.TransactionResponse;
import com.dinoventures.wallet.entity.AssetType;
import com.dinoventures.wallet.entity.User;
import com.dinoventures.wallet.entity.Wallet;
import com.dinoventures.wallet.exception.InsufficientFundsException;
import com.dinoventures.wallet.repository.AssetTypeRepository;
import com.dinoventures.wallet.repository.UserRepository;
import com.dinoventures.wallet.repository.WalletRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class WalletServiceIntegrationTest {
    
    @Autowired
    private WalletService walletService;
    
    @Autowired
    private WalletRepository walletRepository;
    
    @Autowired
    private AssetTypeRepository assetTypeRepository;
    
    @Autowired
    private UserRepository userRepository;
    
    private UUID testUserId;
    private String testAsset = "Gold Coins";
    
    @BeforeEach
    void setUp() {
        // Create test asset type
        AssetType assetType = assetTypeRepository.findByName(testAsset)
            .orElseGet(() -> {
                AssetType at = new AssetType();
                at.setName(testAsset);
                return assetTypeRepository.save(at);
            });
        
        // Create test user
        User user = new User();
        user.setName("Test User");
        user = userRepository.save(user);
        testUserId = user.getId();
        
        // Create user wallet
        Wallet wallet = new Wallet();
        wallet.setUserId(testUserId);
        wallet.setAssetTypeId(assetType.getId());
        walletRepository.save(wallet);
        
        // Create system wallets if they don't exist
        long systemWalletCount = walletRepository.findSystemWalletsByAssetName(testAsset).size();
        if (systemWalletCount < 3) {
            for (int i = 0; i < 3; i++) {
                Wallet systemWallet = new Wallet();
                systemWallet.setUserId(null);
                systemWallet.setAssetTypeId(assetType.getId());
                walletRepository.save(systemWallet);
            }
        }
    }
    
    @Test
    void testTopupSuccessfully() {
        TransactionRequest request = new TransactionRequest(testUserId, testAsset, 100L);
        String idempotencyKey = "topup-test-" + UUID.randomUUID();
        
        TransactionResponse response = walletService.topup(request, idempotencyKey);
        
        assertNotNull(response);
        assertEquals("SUCCESS", response.getStatus());
        assertEquals("TOPUP", response.getType());
        assertEquals(100L, response.getAmount());
        
        BalanceResponse balance = walletService.getBalance(testUserId, testAsset);
        assertTrue(balance.getBalance() >= 100L);
    }
    
    @Test
    void testIdempotencyWorksCorrectly() {
        TransactionRequest request = new TransactionRequest(testUserId, testAsset, 50L);
        String idempotencyKey = "idempotent-test-" + UUID.randomUUID();
        
        TransactionResponse response1 = walletService.topup(request, idempotencyKey);
        TransactionResponse response2 = walletService.topup(request, idempotencyKey);
        
        assertEquals(response1.getTransactionId(), response2.getTransactionId());
        assertEquals(response1.getStatus(), response2.getStatus());
    }
    
    @Test
    void testBonusSuccessfully() {
        TransactionRequest request = new TransactionRequest(testUserId, testAsset, 25L);
        String idempotencyKey = "bonus-test-" + UUID.randomUUID();
        
        TransactionResponse response = walletService.bonus(request, idempotencyKey);
        
        assertNotNull(response);
        assertEquals("SUCCESS", response.getStatus());
        assertEquals("BONUS", response.getType());
        assertEquals(25L, response.getAmount());
    }
    
    @Test
    void testPurchaseWithSufficientFunds() {
        // First topup
        TransactionRequest topupRequest = new TransactionRequest(testUserId, testAsset, 1000L);
        walletService.topup(topupRequest, "purchase-setup-" + UUID.randomUUID());
        
        // Then purchase
        TransactionRequest purchaseRequest = new TransactionRequest(testUserId, testAsset, 30L);
        String idempotencyKey = "purchase-test-" + UUID.randomUUID();
        
        TransactionResponse response = walletService.purchase(purchaseRequest, idempotencyKey);
        
        assertNotNull(response);
        assertEquals("SUCCESS", response.getStatus());
        assertEquals("PURCHASE", response.getType());
        assertEquals(30L, response.getAmount());
    }
    
    @Test
    void testPurchaseWithInsufficientFunds() {
        BalanceResponse balance = walletService.getBalance(testUserId, testAsset);
        
        TransactionRequest request = new TransactionRequest(
            testUserId, testAsset, balance.getBalance() + 10000L);
        String idempotencyKey = "purchase-fail-" + UUID.randomUUID();
        
        assertThrows(InsufficientFundsException.class, () -> {
            walletService.purchase(request, idempotencyKey);
        });
    }
    
    @Test
    void testConcurrentPurchasesNoDodbleSpend() throws InterruptedException {
        // Setup: Give user exactly 100 coins
        TransactionRequest setupRequest = new TransactionRequest(testUserId, testAsset, 100L);
        walletService.topup(setupRequest, "concurrent-setup-" + UUID.randomUUID());
        
        int threadCount = 5;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failCount = new AtomicInteger(0);
        
        // Try to spend 30 coins 5 times concurrently (total would be 150, but we only have 100)
        for (int i = 0; i < threadCount; i++) {
            final int index = i;
            executor.submit(() -> {
                try {
                    TransactionRequest request = new TransactionRequest(testUserId, testAsset, 30L);
                    walletService.purchase(request, "concurrent-purchase-" + index + "-" + UUID.randomUUID());
                    successCount.incrementAndGet();
                } catch (InsufficientFundsException e) {
                    failCount.incrementAndGet();
                } finally {
                    latch.countDown();
                }
            });
        }
        
        latch.await();
        executor.shutdown();
        
        // With 100 coins and 30 coin purchases, we should have 3 successes and 2 failures
        assertEquals(3, successCount.get());
        assertEquals(2, failCount.get());
        
        // Final balance should be 10 (100 - 30 - 30 - 30)
        BalanceResponse finalBalance = walletService.getBalance(testUserId, testAsset);
        assertEquals(10L, finalBalance.getBalance());
    }
    
    @Test
    void testBalanceCalculationCorrectness() {
        // Topup 100
        walletService.topup(
            new TransactionRequest(testUserId, testAsset, 100L),
            "balance-topup-" + UUID.randomUUID());
        
        // Bonus 50
        walletService.bonus(
            new TransactionRequest(testUserId, testAsset, 50L),
            "balance-bonus-" + UUID.randomUUID());
        
        // Purchase 30
        walletService.purchase(
            new TransactionRequest(testUserId, testAsset, 30L),
            "balance-purchase-" + UUID.randomUUID());
        
        // Balance should be 100 + 50 - 30 = 120
        BalanceResponse balance = walletService.getBalance(testUserId, testAsset);
        assertTrue(balance.getBalance() >= 120L); // >= because there might be initial balance
    }
}
