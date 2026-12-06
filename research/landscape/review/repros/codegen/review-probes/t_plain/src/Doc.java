import java.util.UUID; import monolith.pg.*;
@Audited @PgType public record Doc(UUID id, String title, @PgNull String body) {}
