import java.util.UUID; import monolith.pg.*;
@PgQuery("SELECT p.id, p.ssn FROM patient p WHERE p.id = $1") public record SecretView(UUID id, @Encrypted String ssn) {}
