package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT e.id FROM employees e WHERE e.dept = $1 AND e.salary > (SELECT avg(x.salary) FROM employees x)""")
public record SelfSub(UUID id) {}
