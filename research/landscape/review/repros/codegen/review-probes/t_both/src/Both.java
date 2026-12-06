import monolith.pg.*;
@PgType @PgQuery("SELECT x FROM both WHERE x = $1") public record Both(int x) {}
