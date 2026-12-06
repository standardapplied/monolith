import java.util.UUID; import monolith.pg.*;
@Audited @PgType("app.accounts") public record Acct(UUID id, @Tenant String org) {}
