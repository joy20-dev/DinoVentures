package com.dinoventures.wallet.repository;

import com.dinoventures.wallet.entity.Wallet;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface WalletRepository extends JpaRepository<Wallet, UUID> {
    
    @Query("SELECT w FROM Wallet w " +
           "JOIN FETCH w.assetType at " +
           "WHERE w.userId = :userId AND at.name = :assetName")
    Optional<Wallet> findByUserIdAndAssetName(
        @Param("userId") UUID userId,
        @Param("assetName") String assetName
    );
    
    @Query("SELECT w FROM Wallet w " +
           "JOIN FETCH w.assetType at " +
           "WHERE w.userId IS NULL AND at.name = :assetName " +
           "ORDER BY w.createdAt")
    List<Wallet> findSystemWalletsByAssetName(@Param("assetName") String assetName);
    
    /**
     * Lock wallets for update in sorted order to prevent deadlocks
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000")})
    @Query("SELECT w FROM Wallet w WHERE w.id IN :walletIds ORDER BY w.id ASC")
    List<Wallet> lockWalletsForUpdate(@Param("walletIds") List<UUID> walletIds);
    
    /**
     * Calculate balance from ledger entries
     */
    @Query(value = 
        "SELECT COALESCE(SUM(CASE WHEN le.type = 'CREDIT' THEN le.amount ELSE 0 END), 0) - " +
        "       COALESCE(SUM(CASE WHEN le.type = 'DEBIT' THEN le.amount ELSE 0 END), 0) " +
        "FROM ledger_entries le " +
        "WHERE le.wallet_id = :walletId",
        nativeQuery = true)
    Long calculateBalance(@Param("walletId") UUID walletId);
}
