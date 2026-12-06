package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM tasks t WHERE t.a=$2 AND t.b=$3 AND t.c=$4 AND t.d=$5 AND t.e=$6 AND t.f=$7 AND t.g=$8 AND t.h=$9 AND t.status = $10 AND t.board_id = $1""")
public record Dollar10(UUID id) {}
