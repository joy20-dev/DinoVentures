# Dino Ventures - Internal Wallet Service (Spring Boot)

A production-grade internal wallet service implementing double-entry ledger accounting with ACID guarantees, built with Spring Boot and PostgreSQL.

## Table of Contents

- [Overview](#overview)
- [Architecture Decisions](#architecture-decisions)
- [Database Schema](#database-schema)
- [Concurrency & Race Condition Prevention](#concurrency--race-condition-prevention)
- [Idempotency Strategy](#idempotency-strategy)
- [Double-Entry Ledger](#double-entry-ledger)
- [Getting Started](#getting-started)
- [API Documentation](#api-documentation)
- [Testing](#testing)
- [Production Considerations](#production-considerations)

## Overview

This wallet service manages virtual credits (Gold Coins, Diamonds, Loyalty Points) for a gaming/loyalty platform. While the credits are virtual and not real currency, the system is engineered with the same rigor as a financial system to ensure:

- **No lost transactions** - All operations are ACID-compliant
- **No race conditions** - Proper locking and isolation levels
- **No double spending** - Balance validation with row-level locks
- **No negative balances** - Pre-flight checks within transactions
- **Full idempotency** - Safe retries and duplicate request handling

## Tech Stack

- **Java 21** - Latest LTS version
- **Spring Boot 3.2.2** - Modern framework
- **Spring Data JPA** - ORM with Hibernate
- **PostgreSQL 16** - Production database
- **Liquibase** - Database migrations
- **Maven** - Build tool
- **Docker & Docker Compose** - Containerization

## Architecture Decisions

### Why Double-Entry Ledger?

We chose a double-entry ledger architecture over a simple mutable balance column because:

1. **Immutability**: Ledger entries are never modified, only appended
2. **Auditability**: Complete transaction history preserved forever
3. **Correctness**: Balance is derived, not stored - eliminates sync issues
4. **Flexibility**: Easy to add new transaction types or system wallets
5. **Debugging**: Full paper trail for investigating any discrepancy

### Why Not Store Balance Directly?

Storing a mutable `balance` column creates problems:

```java
// WRONG: Race condition
@Query("UPDATE Wallet SET balance = balance - :amount WHERE id = :id")
void deductBalance(@Param("id") UUID id, @Param("amount") Long amount);
```

Problems:
- Lost updates in concurrent scenarios
- No transaction history
- Hard to debug discrepancies
- Complex compensation logic for failures

Our approach:
```java
// RIGHT: Immutable ledger entries
ledgerEntryRepository.save(new LedgerEntry(..., DEBIT, amount));
ledgerEntryRepository.save(new LedgerEntry(..., CREDIT, amount));
// Balance is computed: SUM(CREDIT) - SUM(DEBIT)
```

### Why PostgreSQL Over Redis?

Redis is great for caching, but not for financial correctness:

- **No ACID transactions** across keys
- **No foreign key constraints**
- **No strong consistency** in cluster mode
- **Data loss risk** without proper persistence

PostgreSQL provides:
- ✅ ACID transactions
- ✅ Row-level locking (`PESSIMISTIC_WRITE`)
- ✅ Referential integrity
- ✅ Proven reliability for financial systems

### Why BIGINT for Amounts?

```java
// NEVER use float or double for money
double wrong = 0.1 + 0.2; // 0.30000000000000004

// ALWAYS use Long (BIGINT in DB)
Long correct = 10L + 20L; // 30
```

We store all amounts as BIGINT representing the smallest unit (e.g., 1 coin = 1 unit).

## Database Schema

```
┌─────────────┐
│    User     │
├─────────────┤
│ id (UUID)   │
│ name        │
│ createdAt   │
└─────────────┘
       │
       │ 1:N
       ▼
┌─────────────────┐       ┌──────────────┐
│    Wallet       │  N:1  │  AssetType   │
├─────────────────┤───────┤──────────────┤
│ id (UUID)       │       │ id (UUID)    │
│ userId (NULL?)  │       │ name (UQ)    │
│ assetTypeId     │       │ createdAt    │
│ createdAt       │       └──────────────┘
└─────────────────┘
       │
       │ 1:N
       ▼
┌──────────────────┐      ┌──────────────────┐
│  LedgerEntry     │ N:1  │   Transaction    │
├──────────────────┤──────┤──────────────────┤
│ id (UUID)        │      │ id (UUID)        │
│ transactionId    │      │ type (enum)      │
│ walletId         │      │ idempotencyKey   │
│ type (DEBIT/     │      │ status (enum)    │
│       CREDIT)    │      │ createdAt        │
│ amount (BIGINT)  │      └──────────────────┘
│ createdAt        │
└──────────────────┘
```

### Key Design Principles

1. **System Wallets**: `userId = NULL` for Treasury, Bonus Pool, Revenue
2. **No Balance Column**: Balance derived from ledger entries
3. **UUID Primary Keys**: Better distribution, no sequential contention
4. **Indexed Foreign Keys**: Fast joins and lookups
5. **Enum Types**: Type safety for transaction/entry types

## Concurrency & Race Condition Prevention

### Problem: Double Spend Attack

Without proper locking, two concurrent requests can both pass balance checks:

```
Time    Thread A              Thread B
----    --------              --------
T1      Read balance: 100
T2                            Read balance: 100
T3      Check: 100 >= 60 ✓
T4                            Check: 100 >= 60 ✓
T5      Debit 60
T6                            Debit 60
T7      Balance: 40           Balance: -20 💥
```

### Solution: Pessimistic Locking + Sorted Locking

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@QueryHints({@QueryHint(name = "jakarta.persistence.lock.timeout", value = "5000")})
@Query("SELECT w FROM Wallet w WHERE w.id IN :walletIds ORDER BY w.id ASC")
List<Wallet> lockWalletsForUpdate(@Param("walletIds") List<UUID> walletIds);
```

Implementation in service:

```java
// 1. Sort wallet IDs (prevent deadlocks)
List<UUID> sortedWalletIds = Arrays.asList(debitWalletId, creditWalletId);
sortedWalletIds.sort(UUID::compareTo);

// 2. Lock wallets in sorted order with PESSIMISTIC_WRITE
List<Wallet> lockedWallets = walletRepository.lockWalletsForUpdate(sortedWalletIds);

// 3. Compute current balance
Long balance = walletRepository.calculateBalance(walletId);

// 4. Validate sufficient funds
if (balance < amount) throw new InsufficientFundsException();

// 5. Insert ledger entries
ledgerEntryRepository.save(debitEntry);
ledgerEntryRepository.save(creditEntry);

// 6. Commit transaction (automatic)
```

### Why REPEATABLE READ Isolation?

```java
@Transactional(isolation = Isolation.REPEATABLE_READ, timeout = 10)
public TransactionResponse purchase(TransactionRequest request, String idempotencyKey) {
    // All operations here are isolated
}
```

Isolation Levels Comparison:

| Level            | Lost Updates | Dirty Reads | Non-Repeatable Reads | Phantom Reads |
|------------------|--------------|-------------|----------------------|---------------|
| Read Uncommitted | ❌           | ❌          | ❌                   | ❌            |
| Read Committed   | ✅           | ✅          | ❌                   | ❌            |
| Repeatable Read  | ✅           | ✅          | ✅                   | ✅            |
| Serializable     | ✅           | ✅          | ✅                   | ✅            |

We use **REPEATABLE READ** because:
- Prevents all relevant anomalies for financial transactions
- Better performance than SERIALIZABLE
- Supported by PostgreSQL with MVCC

### Deadlock Prevention: Deterministic Locking Order

```java
// BAD: Random lock order causes deadlocks
lockWallet(walletA);
lockWallet(walletB);

// GOOD: Sorted lock order
List<UUID> sortedIds = Arrays.asList(walletA.getId(), walletB.getId());
sortedIds.sort(UUID::compareTo);
walletRepository.lockWalletsForUpdate(sortedIds);
```

## Idempotency Strategy

### Why Idempotency Matters

Network failures can cause duplicate requests:

```
Client          API             Database
  │              │                  │
  │─────POST────>│                  │
  │              │─────INSERT──────>│
  │              │<────SUCCESS──────│
  │              │                  │
  │    (timeout) │                  │
  │─────RETRY───>│                  │
  │              │─────INSERT──────>│
  │              │<────DUPLICATE!───│
```

### Solution: Idempotency Keys

Every POST request requires an `Idempotency-Key` header:

```bash
curl -X POST http://localhost:3000/api/v1/transactions/topup \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: unique-key-12345" \
  -d '{"userId": "...", "asset": "Gold Coins", "amount": 100}'
```

Implementation:

```java
// 1. Check if transaction exists
Optional<Transaction> existingTx = transactionRepository.findByIdempotencyKey(idempotencyKey);
if (existingTx.isPresent()) {
    return buildResponse(existingTx.get(), request); // Return cached result
}

// 2. Create transaction within DB transaction
@Transactional
public TransactionResponse topup(...) {
    Transaction tx = new Transaction();
    tx.setIdempotencyKey(idempotencyKey); // UNIQUE constraint
    tx.setStatus(TransactionStatus.PENDING);
    transactionRepository.save(tx);
    
    // Create ledger entries...
    
    tx.setStatus(TransactionStatus.SUCCESS);
    transactionRepository.save(tx);
}
```

The UNIQUE constraint on `idempotencyKey` prevents duplicates even in race conditions.

## Double-Entry Ledger

Every financial transaction has two sides:

```
TOPUP (100 Gold Coins):
  Debit:  Treasury Wallet     -100
  Credit: User Wallet         +100
  Net:                          0

BONUS (50 Gold Coins):
  Debit:  Bonus Pool Wallet   -50
  Credit: User Wallet         +50
  Net:                          0

PURCHASE (30 Gold Coins):
  Debit:  User Wallet         -30
  Credit: Revenue Wallet      +30
  Net:                          0
```

### Balance Calculation

```sql
SELECT 
  COALESCE(SUM(CASE WHEN type = 'CREDIT' THEN amount ELSE 0 END), 0) -
  COALESCE(SUM(CASE WHEN type = 'DEBIT' THEN amount ELSE 0 END), 0)
FROM ledger_entries
WHERE wallet_id = ?;
```

## Getting Started

### Prerequisites

- Java 21 or later
- Maven 3.9+
- Docker & Docker Compose (for containerized setup)
- PostgreSQL 16+ (for local development)

### Quick Start with Docker

```bash
# Clone repository
git clone <repo-url>
cd dino-ventures-wallet

# Start services (PostgreSQL + API)
docker-compose up --build

# API will be available at http://localhost:3000
# Database will be auto-migrated and seeded with test data
```

### Local Development Setup

```bash
# Install dependencies
mvn clean install

# Copy environment file
cp .env.example .env

# Start PostgreSQL (via Docker)
docker run -d \
  --name postgres-wallet \
  -e POSTGRES_DB=dino_wallet \
  -e POSTGRES_USER=postgres \
  -e POSTGRES_PASSWORD=postgres \
  -p 5432:5432 \
  postgres:16-alpine

# Run application
mvn spring-boot:run

# Or build and run JAR
mvn clean package
java -jar target/wallet-service-1.0.0.jar
```

## API Documentation

### Base URL

```
http://localhost:3000/api/v1
```

### Endpoints

#### 1. Get Balance

```http
GET /wallets/{userId}/balance?asset=Gold%20Coins
```

**Response:**
```json
{
  "userId": "123e4567-e89b-12d3-a456-426614174000",
  "asset": "Gold Coins",
  "balance": 150
}
```

**Status Codes:**
- `200` - Success
- `404` - Wallet not found

---

#### 2. Top Up

```http
POST /transactions/topup
Idempotency-Key: unique-key-12345
Content-Type: application/json

{
  "userId": "123e4567-e89b-12d3-a456-426614174000",
  "asset": "Gold Coins",
  "amount": 100
}
```

**Response:**
```json
{
  "transactionId": "789e4567-e89b-12d3-a456-426614174000",
  "status": "SUCCESS",
  "type": "TOPUP",
  "userId": "123e4567-e89b-12d3-a456-426614174000",
  "asset": "Gold Coins",
  "amount": 100,
  "createdAt": "2026-02-11T10:30:00"
}
```

**Status Codes:**
- `200` - Success
- `400` - Invalid input
- `401` - Missing idempotency key
- `404` - User or asset not found
- `409` - Duplicate idempotency key (returns existing transaction)

---

#### 3. Give Bonus

```http
POST /transactions/bonus
Idempotency-Key: unique-key-67890
Content-Type: application/json

{
  "userId": "123e4567-e89b-12d3-a456-426614174000",
  "asset": "Diamonds",
  "amount": 50
}
```

Same response format as Top Up.

---

#### 4. Process Purchase

```http
POST /transactions/purchase
Idempotency-Key: unique-key-11111
Content-Type: application/json

{
  "userId": "123e4567-e89b-12d3-a456-426614174000",
  "asset": "Gold Coins",
  "amount": 30
}
```

**Status Codes:**
- `200` - Success
- `422` - Insufficient funds

---

### Sample cURL Requests

```bash
# Get user IDs from database logs after startup
# Example: USER_A_ID=123e4567-e89b-12d3-a456-426614174000

# Check balance
curl "http://localhost:3000/api/v1/wallets/$USER_A_ID/balance?asset=Gold%20Coins"

# Top up 200 coins
curl -X POST http://localhost:3000/api/v1/transactions/topup \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: topup-$(date +%s)" \
  -d "{\"userId\":\"$USER_A_ID\",\"asset\":\"Gold Coins\",\"amount\":200}"

# Give 100 diamond bonus
curl -X POST http://localhost:3000/api/v1/transactions/bonus \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: bonus-$(date +%s)" \
  -d "{\"userId\":\"$USER_A_ID\",\"asset\":\"Diamonds\",\"amount\":100}"

# Purchase for 50 coins
curl -X POST http://localhost:3000/api/v1/transactions/purchase \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: purchase-$(date +%s)" \
  -d "{\"userId\":\"$USER_A_ID\",\"asset\":\"Gold Coins\",\"amount\":50}"

# Try insufficient funds (should fail with 422)
curl -X POST http://localhost:3000/api/v1/transactions/purchase \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: purchase-fail-$(date +%s)" \
  -d "{\"userId\":\"$USER_A_ID\",\"asset\":\"Gold Coins\",\"amount\":999999}"

# Test idempotency (same key twice)
KEY="idempotency-test-123"
curl -X POST http://localhost:3000/api/v1/transactions/topup \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $KEY" \
  -d "{\"userId\":\"$USER_A_ID\",\"asset\":\"Gold Coins\",\"amount\":10}"

curl -X POST http://localhost:3000/api/v1/transactions/topup \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $KEY" \
  -d "{\"userId\":\"$USER_A_ID\",\"asset\":\"Gold Coins\",\"amount\":10}"
# Second request returns same transaction, balance only increases once
```

## Testing

### Run All Tests

```bash
# Run tests with Maven
mvn test

# Run with coverage
mvn clean test jacoco:report
```

### Test Coverage

Our test suite includes:

1. **Basic Operations**
   - Successful topup
   - Successful bonus
   - Successful purchase

2. **Idempotency Tests**
   - Duplicate requests return same result
   - Balance only changes once

3. **Concurrency Tests**
   - Concurrent purchases don't cause double-spend
   - Proper transaction isolation

4. **Validation Tests**
   - Insufficient funds rejection (422)
   - Invalid amounts rejection (400)

5. **Balance Integrity**
   - Balance correctly computed from ledger
   - Multiple operations maintain accuracy

### Manual Concurrency Testing

```bash
# Terminal 1
seq 1 10 | xargs -P 10 -I {} curl -X POST http://localhost:3000/api/v1/transactions/purchase \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: concurrent-{}" \
  -d '{"userId":"USER_ID","asset":"Gold Coins","amount":20}'

# Check final balance
curl "http://localhost:3000/api/v1/wallets/USER_ID/balance?asset=Gold%20Coins"
```

## Production Considerations

### Monitoring & Observability

1. **Metrics to Track:**
   - Transaction success/failure rates
   - Latency percentiles (p50, p95, p99)
   - Concurrent transaction count
   - Database connection pool usage
   - Lock wait times

2. **Spring Boot Actuator:**
   ```xml
   <dependency>
       <groupId>org.springframework.boot</groupId>
       <artifactId>spring-boot-starter-actuator</artifactId>
   </dependency>
   ```

3. **Alerts to Set:**
   - High transaction failure rate
   - Deadlock occurrence
   - Database connection exhaustion
   - Unusual balance discrepancies

### Scalability

1. **Database:**
   - Add read replicas for balance queries
   - Partition ledger_entries by date for old data
   - Archive old transactions to cold storage

2. **Application:**
   - Horizontal scaling behind load balancer
   - HikariCP connection pooling (already configured)
   - Redis caching for read-heavy operations

### Security

1. **Input Validation:**
   - Bean Validation (@Valid, @NotNull, @Positive)
   - UUID format validation
   - Sanitize all inputs

2. **Authentication/Authorization:**
   - Add Spring Security
   - Implement JWT or OAuth2
   - User-level permissions

3. **Data Protection:**
   - Encrypt database at rest
   - Use SSL/TLS for connections
   - Regular backups with PITR

### Performance Optimization

1. **Database Indexes:**
   - Already indexed on walletId, transactionId, idempotencyKey
   - Monitor slow query log

2. **JPA Optimization:**
   - Batch inserts enabled
   - Second-level cache for asset types
   - Query optimization with @QueryHints

## Architecture Highlights

### What Makes This Production-Grade?

✅ **ACID Transactions** - Spring @Transactional with REPEATABLE_READ  
✅ **Idempotency** - Safe retries via unique constraints  
✅ **Concurrency Safe** - PESSIMISTIC_WRITE locks prevent race conditions  
✅ **Audit Trail** - Immutable ledger, full history  
✅ **Type Safety** - Java strong typing + JPA enums  
✅ **Proper Error Handling** - @RestControllerAdvice with specific exceptions  
✅ **Comprehensive Tests** - JUnit 5 integration tests  
✅ **Docker Ready** - One command deployment  
✅ **Database Migrations** - Liquibase for version control  

### Trade-offs Made

| Decision | Benefit | Trade-off |
|----------|---------|-----------|
| Double-entry ledger | Auditability, correctness | Slightly slower than mutable balance |
| REPEATABLE READ | Prevents anomalies | Lower concurrency than READ COMMITTED |
| PESSIMISTIC locks | Prevents double-spend | Serializes conflicting operations |
| BIGINT for amounts | No rounding errors | Must use Long type |
| UUID primary keys | Better distribution | Larger index size (16 bytes vs 8) |

## Project Structure

```
src/
├── main/
│   ├── java/com/dinoventures/wallet/
│   │   ├── WalletServiceApplication.java
│   │   ├── controller/
│   │   │   └── WalletController.java
│   │   ├── service/
│   │   │   └── WalletService.java
│   │   ├── repository/
│   │   │   ├── WalletRepository.java
│   │   │   ├── TransactionRepository.java
│   │   │   ├── LedgerEntryRepository.java
│   │   │   └── AssetTypeRepository.java
│   │   ├── entity/
│   │   │   ├── User.java
│   │   │   ├── Wallet.java
│   │   │   ├── AssetType.java
│   │   │   ├── Transaction.java
│   │   │   └── LedgerEntry.java
│   │   ├── dto/
│   │   │   ├── TransactionRequest.java
│   │   │   ├── TransactionResponse.java
│   │   │   └── BalanceResponse.java
│   │   └── exception/
│   │       ├── GlobalExceptionHandler.java
│   │       ├── ResourceNotFoundException.java
│   │       └── InsufficientFundsException.java
│   └── resources/
│       ├── application.properties
│       └── db/changelog/
│           ├── db.changelog-master.xml
│           ├── 001-initial-schema.xml
│           └── 002-seed-data.xml
└── test/
    └── java/com/dinoventures/wallet/
        └── service/
            └── WalletServiceIntegrationTest.java
```

## License

MIT

## Support

For issues or questions, please open a GitHub issue.

---

**Built with ❤️ for Dino Ventures using Spring Boot**
