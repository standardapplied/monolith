package rv;
import java.lang.foreign.*; import java.math.BigDecimal; import java.time.*; import java.util.*;
import monolith.pg.Json; import monolith.pg.runtime.Pg;
public class Main {
  static void t(String name, java.util.concurrent.Callable<Object> c) {
    try { System.out.println(name + " -> " + c.call()); }
    catch (Throwable e) { System.out.println(name + " -> THROWS " + e.getClass().getSimpleName() + ": " + e.getMessage()); }
  }
  static String hex(byte[] b) { return HexFormat.of().formatHex(b); }
  public static void main(String[] a) throws Exception {
    UUID u = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");
    var all = AllBuilder.of(u, "héllo", new byte[]{1,2}, new BigDecimal("-12345.6700"), new Json("{\"a\":1}"),
        new int[]{1,-2}, new long[]{Long.MIN_VALUE}, new String[]{"x", null, ""},
        Integer.MIN_VALUE, Long.MAX_VALUE, (short) -3, true, Math.PI, 1.5f,
        LocalDate.of(1999,12,31), LocalTime.of(23,59,59,999_999_000), LocalDateTime.of(1969,7,20,20,17,40,123_456_000),
        Instant.parse("1969-12-31T23:59:59.999999Z"), OffsetDateTime.parse("2026-01-02T03:04:05.123456+05:30"));
    System.out.println("ROUNDTRIP " + all.a() + " " + all.b() + " " + hex(all.c()) + " " + all.d() + " " + all.e() + " "
        + Arrays.toString(all.f()) + Arrays.toString(all.g()) + Arrays.toString(all.h()) + " " + all.i() + " " + all.j()
        + " " + all.k() + " " + all.l() + " " + all.m() + " " + all.n() + " " + all.o() + " " + all.p() + " " + all.q()
        + " " + all.r() + " " + all.s());
    var nul = NulBuilder.of(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null);
    System.out.println("ALLNULL " + nul.a()+nul.b()+nul.c()+nul.d()+nul.e()+nul.f()+nul.g()+nul.h()+nul.i()+nul.j()+nul.k()+nul.l()+nul.m()+nul.n()+nul.o()+nul.p()+nul.q()+nul.r()+nul.s());
    t("Instant.MAX builder", () -> TmBuilder.of(Instant.MAX, LocalDate.of(2000,1,1)).r());
    t("Instant year 300000", () -> TmBuilder.of(Instant.parse("+300000-01-01T00:00:00Z"), LocalDate.of(2000,1,1)).r());
    t("LocalDate.MAX builder", () -> TmBuilder.of(Instant.EPOCH, LocalDate.MAX).o());
    t("nanos truncated", () -> TmBuilder.of(Instant.parse("2026-01-01T00:00:00.000000999Z"), LocalDate.of(2000,1,1)).r());
    t("truncated segment read", () -> new AllReader(MemorySegment.ofArray(new byte[10])).b());
    byte[] evil = all.bytes(); // hostile var header: offset/len pointing outside
    MemorySegment es = MemorySegment.ofArray(evil); 
    es.set(ValueLayout.JAVA_INT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN), 16, 0); // b.off = 0
    es.set(ValueLayout.JAVA_INT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN), 20, 16); // b.len = 16
    t("var header pointing into fixed area", () -> hex(new AllReader(es).b().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)).length());

    String ci = System.getenv("MONOLITH_TEST_CONNINFO");
    try (Arena ar = Arena.ofConfined()) {
      MemorySegment c = Pg.connect(ar, ci).getOrThrow();
      Pg.exec(ar, c, """
        DROP TABLE IF EXISTS rv_tasks; DROP TABLE IF EXISTS rv_odd;
        CREATE TABLE rv_tasks (id uuid, board_id uuid, title text, done boolean, assignee text, note text, qty int, big bigint, created timestamptz, price float8);
        INSERT INTO rv_tasks VALUES ('00112233-4455-6677-8899-aabbccddeeff', '00000000-0000-0000-0000-000000000001', 'hello', true, NULL, NULL, NULL, 42, '2026-01-01T00:00:00Z', 1.5);
        CREATE TABLE rv_odd (k int, arr int[], arr2 text[], num numeric, tm time, ts timestamptz, d date);
        INSERT INTO rv_odd VALUES (1, '{1,NULL,3}', '{{a,b},{c,d}}', 'NaN', '24:00:00', 'infinity', 'infinity');
        """).getOrThrow();
      UUID b = UUID.fromString("00000000-0000-0000-0000-000000000001");
      t("NoNullMark (assignee NULL, not @PgNull) id", () -> { var r = NoNullMarkQuery.run(ar, c, b).get(0); return r.id() + " title=" + r.title() + " done=" + r.done() + " assignee='" + r.assignee() + "'"; });
      t("PartNull (qty NULL, not @PgNull)", () -> { var r = PartNullQuery.run(ar, c, b).get(0); return r.id() + " note=" + r.note() + " qty=" + r.qty(); });
      t("Fewer columns than components", () -> { var r = FewerQuery.run(ar, c, b).get(0); return r.id() + " title='" + r.title() + "'"; });
      t("More columns than components", () -> { var r = MoreQuery.run(ar, c, b).get(0); return r.id() + " title='" + r.title() + "'"; });
      t("Swapped same-width columns", () -> { var r = SwapQuery.run(ar, c, b).get(0); return r.created() + " big=" + r.big(); });
      t("uuid,int4 read as String,String", () -> { var r = UuidAsTextQuery.run(ar, c, b).get(0); return "id='" + r.id() + "' qty='" + r.qty() + "'"; });
      t("float8 1.5 read as long", () -> FloatAsLongQuery.run(ar, c, b).get(0).price());
      t("sum(bigint)=numeric read as long", () -> SumAsLongQuery.run(ar, c, b).get(0).total());
      var odd = OddQuery.run(ar, c, 1).get(0);
      t("int[] with NULL element", () -> Arrays.toString(odd.arr()));
      t("2-D text[]", () -> Arrays.toString(odd.arr2()));
      t("numeric NaN", () -> odd.num());
      t("time 24:00:00", () -> odd.tm());
      t("timestamptz infinity", () -> odd.ts());
      t("date infinity", () -> odd.d());
      java.nio.file.Files.write(java.nio.file.Path.of(a[0], "odd.bin"), odd.bytes());
      Pg.finish(c);
    }
  }
}
