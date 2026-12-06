package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT T.id FROM Tasks T WHERE T.Board_Id = $1""")
public record Upper(UUID id) {}
