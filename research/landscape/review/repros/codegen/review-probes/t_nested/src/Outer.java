package app;
import monolith.pg.*;
public class Outer { @PgType public record Inner(int x) {} }
