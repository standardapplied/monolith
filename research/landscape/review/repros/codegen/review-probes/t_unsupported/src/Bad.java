import java.util.*; import monolith.pg.*;
@PgType public record Bad(Optional<String> a, UUID[] b, Bad.Color c, char d, byte e, List<String> f, java.sql.Timestamp g) { enum Color {R} }
