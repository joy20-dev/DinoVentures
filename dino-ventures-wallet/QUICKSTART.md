# Quick Start Guide - Dino Ventures Wallet (Spring Boot)

## 🚀 Get Running in 60 Seconds

### Option 1: Docker (Recommended)

```bash
# 1. Navigate to project
cd dino-ventures-wallet

# 2. Start everything
docker-compose up --build

# 3. Wait for "Started WalletServiceApplication"
# Database is auto-migrated and seeded with test data!
```

### Option 2: Local Development

```bash
# 1. Start PostgreSQL
docker run -d \
  --name postgres-wallet \
  -e POSTGRES_DB=dino_wallet \
  -e POSTGRES_USER=postgres \
  -e POSTGRES_PASSWORD=postgres \
  -p 5432:5432 \
  postgres:16-alpine

# 2. Build and run
mvn clean install
mvn spring-boot:run

# Or run the JAR
mvn clean package
java -jar target/wallet-service-1.0.0.jar
```

## 🧪 Test It Out

After starting, check the logs for user IDs:

```
Liquibase: Successfully seeded database
User A: 123e4567-e89b-12d3-a456-426614174000
User B: 789e4567-e89b-12d3-a456-426614174000
```

### Try These Commands

```bash
# Set your user ID (copy from logs)
export USER_ID="123e4567-e89b-12d3-a456-426614174000"

# 1. Check initial balance
curl "http://localhost:3000/api/v1/wallets/$USER_ID/balance?asset=Gold%20Coins"
# Response: {"userId":"...","asset":"Gold Coins","balance":100}

# 2. Add 500 coins
curl -X POST http://localhost:3000/api/v1/transactions/topup \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: topup-$(date +%s)" \
  -d "{\"userId\":\"$USER_ID\",\"asset\":\"Gold Coins\",\"amount\":500}"

# 3. Check new balance
curl "http://localhost:3000/api/v1/wallets/$USER_ID/balance?asset=Gold%20Coins"
# Response: {"userId":"...","asset":"Gold Coins","balance":600}

# 4. Make a purchase
curl -X POST http://localhost:3000/api/v1/transactions/purchase \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: purchase-$(date +%s)" \
  -d "{\"userId\":\"$USER_ID\",\"asset\":\"Gold Coins\",\"amount\":150}"

# 5. Check final balance
curl "http://localhost:3000/api/v1/wallets/$USER_ID/balance?asset=Gold%20Coins"
# Response: {"userId":"...","asset":"Gold Coins","balance":450}
```

### Test Idempotency

```bash
# Same idempotency key twice = same transaction
KEY="test-idempotency-123"

curl -X POST http://localhost:3000/api/v1/transactions/topup \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $KEY" \
  -d "{\"userId\":\"$USER_ID\",\"asset\":\"Gold Coins\",\"amount\":100}"

# Run again with SAME key
curl -X POST http://localhost:3000/api/v1/transactions/topup \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $KEY" \
  -d "{\"userId\":\"$USER_ID\",\"asset\":\"Gold Coins\",\"amount\":100}"

# Balance only increases by 100 (not 200)!
```

### Test Insufficient Funds

```bash
# Try to spend more than you have
curl -X POST http://localhost:3000/api/v1/transactions/purchase \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: fail-$(date +%s)" \
  -d "{\"userId\":\"$USER_ID\",\"asset\":\"Gold Coins\",\"amount\":999999}"

# Response: HTTP 422 - Insufficient funds
```

## 📊 Inspect the Database

```bash
# Connect to PostgreSQL
docker exec -it dino-wallet-db psql -U postgres -d dino_wallet

# Run queries
SELECT * FROM users;
SELECT * FROM asset_types;
SELECT * FROM wallets WHERE user_id IS NOT NULL;
SELECT * FROM transactions ORDER BY created_at DESC LIMIT 5;
SELECT * FROM ledger_entries ORDER BY created_at DESC LIMIT 10;

# Check balance calculation
SELECT 
  w.id,
  u.name,
  at.name as asset,
  COALESCE(SUM(CASE WHEN le.type = 'CREDIT' THEN le.amount ELSE 0 END), 0) -
  COALESCE(SUM(CASE WHEN le.type = 'DEBIT' THEN le.amount ELSE 0 END), 0) as balance
FROM wallets w
LEFT JOIN users u ON w.user_id = u.id
LEFT JOIN asset_types at ON w.asset_type_id = at.id
LEFT JOIN ledger_entries le ON le.wallet_id = w.id
WHERE u.id IS NOT NULL
GROUP BY w.id, u.name, at.name;
```

## 🧪 Run Tests

```bash
# Run all tests
mvn test

# Run with coverage report
mvn clean test jacoco:report
# Report: target/site/jacoco/index.html
```

## 🛑 Stop Everything

```bash
# Stop and remove containers + volumes
docker-compose down -v

# Or just stop (keep data)
docker-compose down
```

## 🎯 Key Files to Explore

- `src/main/java/.../service/WalletService.java` - Core business logic
- `src/main/java/.../repository/WalletRepository.java` - DB with locking
- `src/main/java/.../entity/` - JPA entities
- `src/main/resources/db/changelog/` - Liquibase migrations
- `src/main/resources/application.properties` - Configuration

## 💡 Pro Tips

1. **Idempotency Keys**: Use UUID or timestamp-based keys in production
2. **Concurrency**: System handles concurrent requests with PESSIMISTIC_WRITE locks
3. **Monitoring**: Enable Spring Boot Actuator for metrics
4. **Database**: All amounts stored as BIGINT (Long in Java)

## 🆘 Troubleshooting

**Port 3000 already in use?**
```bash
# Change port in application.properties
server.port=3001

# Or in docker-compose.yml
ports:
  - "3001:3000"
```

**Database connection failed?**
```bash
# Wait for database to be ready
docker-compose logs postgres | grep "ready to accept connections"
```

**Build failed?**
```bash
# Clean rebuild
mvn clean install -U

# Or with Docker
docker-compose down -v
docker-compose build --no-cache
docker-compose up
```

**Tests failing?**
```bash
# Make sure H2 dependency is in pom.xml
# Check test logs for details
mvn test -X
```

## 📖 Maven Commands Cheat Sheet

```bash
# Clean build
mvn clean install

# Run without tests
mvn clean install -DskipTests

# Run specific test
mvn test -Dtest=WalletServiceIntegrationTest

# Generate JAR
mvn clean package

# Run application
mvn spring-boot:run

# Debug mode
mvn spring-boot:run -Dspring-boot.run.jvmArguments="-Xdebug -Xrunjdwp:transport=dt_socket,server=y,suspend=n,address=5005"
```

---

**Ready to build something amazing? Start with `docker-compose up --build` and you're good to go! 🚀**
