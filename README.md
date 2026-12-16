# AccOffice Backend

Java 17, Spring Boot 3, PostgreSQL 16, Flyway, JWT và MinIO.

## Chạy local

Hạ tầng dùng Compose tại repo docs. [Hướng dẫn local](../../docs/README.md#chạy-local) mô tả chạy cả workspace hoặc từng tiến trình.

Từ thư mục acc-office chạy script khởi tạo rồi bật PostgreSQL và MinIO.

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File docs/scripts/Initialize-Local.ps1
docker compose -f docs/docker-compose.yaml up -d --wait
```

Tại thư mục backend chạy lệnh sau. Spring Boot tự đọc .env ở working directory. Script Initialize-Local.ps1 đồng bộ file đó từ docs/.env. Biến môi trường của tiến trình có ưu tiên cao hơn file.

```powershell
mvn.cmd spring-boot:run
```

API tại http://127.0.0.1:8080/api, Swagger tại /swagger-ui/index.html và health tại /actuator/health. Cấu hình dev dùng admin/admin123. DEV_LOGIN_ENABLED=true khôi phục tài khoản này khi backend khởi động. Các thông số local nằm trong docs/.local/access.md.

## Kiểm tra

```powershell
mvn.cmd test
mvn.cmd -DskipTests package
```

Bộ kiểm thử tích hợp chạy khi TEST_DB_URL trỏ tới DB PostgreSQL có tên kết thúc bằng _test. Nếu không đặt biến này, Maven bỏ qua các bài tích hợp. Dùng DB_USER và DB_PASSWORD tương ứng với DB thử nghiệm.

```powershell
$env:TEST_DB_URL='jdbc:postgresql://127.0.0.1:5432/accoffice_test'
mvn.cmd test
```

Không commit .env hoặc khóa JWT. Các tài khoản dev cố định được mô tả trong .env.example. Migration nằm trong src/main/resources/db/migration.
