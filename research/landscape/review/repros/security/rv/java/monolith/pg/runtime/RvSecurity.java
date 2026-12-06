package monolith.pg.runtime;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;


class RvSecurity {
  public static void main(String[] args) { var t = new RvSecurity(); t.crypto(); t.database(); }
  private static final String ADMIN = System.getenv("MONOLITH_TEST_CONNINFO");
  private static final String APP = ADMIN + " user=mono_app";
  private static final byte[] KEY = "monolith-demo-key-32-bytes-long!".getBytes();

  private static void say(String s) { System.out.println("RV| " + s); }

  private static String outcome(Runnable r) {
    try { r.run(); return "OK"; } catch (Throwable t) {
      return t.getClass().getName() + ": " + String.valueOf(t.getMessage()).replace("\n", "\\n")
          + (t.getCause() != null ? " <- " + t.getCause() : "");
    }
  }


  void crypto() {
    PgCrypto.setKey(KEY);
    byte[] v2 = PgCrypto.encrypt("ATTACKER-CHOSEN-OR-COPIED-VALUE");           // unbound, e.g. queue payload / legacy row
    say("C1 v2 blob first byte=" + v2[0] + " decrypt(v2, \"patient.ssn\") -> " + PgCrypto.decrypt(v2, "patient.ssn"));
    byte[] v3other = PgCrypto.encrypt("other column", "patient.notes");
    say("C1b v3 blob of patient.notes under patient.ssn -> " + outcome(() -> PgCrypto.decrypt(v3other, "patient.ssn")));
    byte[] v3 = PgCrypto.encrypt("123-45-6789", "patient.ssn");
    say("C2 empty blob -> " + outcome(() -> PgCrypto.decrypt(new byte[0], "patient.ssn")));
    say("C2 null blob -> " + outcome(() -> PgCrypto.decrypt(null, "patient.ssn")));
    say("C2 1-byte blob {3} -> " + outcome(() -> PgCrypto.decrypt(new byte[] {3}, "patient.ssn")));
    say("C2 truncated(10) -> " + outcome(() -> PgCrypto.decrypt(Arrays.copyOf(v3, 10), "patient.ssn")));
    say("C2 wrapped-len 0 -> " + outcome(() -> PgCrypto.decrypt(new byte[] {3, 1, '0', 0, 0, 1,2,3,4,5,6,7,8,9,10,11,12}, "patient.ssn")));
    say("C2 version 1 -> " + outcome(() -> PgCrypto.decrypt(new byte[] {1, 0}, "patient.ssn")));
    byte[] flipped = v3.clone(); flipped[flipped.length - 1] ^= 1;
    say("C3 tampered tag -> " + outcome(() -> PgCrypto.decrypt(flipped, "patient.ssn")));
    byte[] evilId = "x\n2026-11-22 ERROR forged log line".getBytes(StandardCharsets.UTF_8);
    byte[] blob = new byte[v3.length - 1 + evilId.length]; blob[0] = 3; blob[1] = (byte) evilId.length;
    System.arraycopy(evilId, 0, blob, 2, evilId.length);
    System.arraycopy(v3, 3, blob, 2 + evilId.length, v3.length - 3);
    say("C4 unknown key id -> " + outcome(() -> PgCrypto.decrypt(blob, "patient.ssn")));
    var longId = new LocalKeyProvider(); longId.addKey("k".repeat(300), KEY); PgCrypto.setKeyProvider(longId);
    byte[] lost = PgCrypto.encrypt("written fine", "patient.ssn");
    say("C5 key id of 300 chars: encrypt OK (" + lost.length + " bytes), decrypt -> " + outcome(() -> PgCrypto.decrypt(lost, "patient.ssn")));
    var order = new LocalKeyProvider(); order.addKey("2026", KEY); order.addKey("2025", "another-demo-key-32-bytes-long!!".getBytes());
    say("C6 addKey(2026) then addKey(2025): current write key id = " + order.wrap(new byte[32]).keyId());
    say("C7 MONOLITH_FIELD_KEY not base64 -> " + outcome(() -> PgCrypto.loadKeyFromEnv("monolith-demo-key-32-bytes-long!")));
    say("C7 MONOLITH_FIELD_KEY 16 bytes -> " + outcome(() -> PgCrypto.loadKeyFromEnv("AAAAAAAAAAAAAAAAAAAAAA==")));
    PgCrypto.setKeyProvider(new LocalKeyProvider());
    say("C8 no key configured: encrypt -> " + outcome(() -> PgCrypto.encrypt("x", "patient.ssn")));
    PgCrypto.setKey(KEY);
    say("C9 ciphertext length for 1/11/100 char plaintext: " + PgCrypto.encrypt("1", "c").length + "/"
        + PgCrypto.encrypt("123-45-6789", "c").length + "/" + PgCrypto.encrypt("x".repeat(100), "c").length);
    PgCrypto.setKey("another-demo-key-32-bytes-long!!".getBytes());
    say("C10 after PgCrypto.setKey(newKey): old value -> " + outcome(() -> PgCrypto.decrypt(v3, "patient.ssn")));
  }


  void database() {
    try (Arena a = Arena.ofShared()) {
      MemorySegment admin = Pg.connect(a, ADMIN).getOrThrow();
      Pg.exec(a, admin, "DROP TABLE IF EXISTS rv_person; CREATE TABLE rv_person (mrn text PRIMARY KEY, name text NOT NULL,"
          + " dx text NOT NULL CHECK (length(dx) < 20)); GRANT ALL ON rv_person TO mono_app;"
          + " DELETE FROM acct; INSERT INTO acct VALUES (gen_random_uuid(), '', 666), (gen_random_uuid(), 'acme', 1);"
          + " DELETE FROM monolith_grant").getOrThrow();
      MemorySegment app = Pg.connect(a, APP).getOrThrow();

      // D1 PgSession with null / blank tenant
      Pg.exec(a, app, "BEGIN").getOrThrow();
      say("D1 PgSession.tenant(null) -> " + outcome(() -> PgSession.tenant(a, app, null))
          + "; tenant now=" + Pg.textColumn(a, app, "SELECT quote_nullable(current_setting('app.tenant', true))").getOrThrow()
          + "; visible=" + Pg.textColumn(a, app, "SELECT org || '/' || balance FROM acct").getOrThrow());
      Pg.exec(a, app, "ROLLBACK").getOrThrow();
      Pg.exec(a, app, "BEGIN").getOrThrow();
      say("D1 PgSession.tenant(\"\") -> " + outcome(() -> PgSession.tenant(a, app, ""))
          + "; visible=" + Pg.textColumn(a, app, "SELECT org || '/' || balance FROM acct").getOrThrow());
      Pg.exec(a, app, "ROLLBACK").getOrThrow();
      say("D1 PgSession.tenant outside a transaction -> " + outcome(() -> PgSession.tenant(a, app, "acme"))
          + "; visible=" + Pg.textColumn(a, app, "SELECT org || '/' || balance FROM acct").getOrThrow());

      // D2 error text carries row values and SQL
      var p = PgParam.bind(a, "MRN-1", "Jane Roe", "HIV positive");
      Pg.clear(Pg.execParamsBinary(a, app, "INSERT INTO rv_person VALUES ($1,$2,$3)", p.values(), p.lengths(), p.formats()).getOrThrow());
      var dup = Pg.execParamsBinary(a, app, "INSERT INTO rv_person VALUES ($1,$2,$3)", p.values(), p.lengths(), p.formats());
      say("D2 duplicate key failure text -> " + ((Result.Failure<?>) dup).error().replace("\n", "\\n"));
      var p2 = PgParam.bind(a, "MRN-2", "John Doe", "schizophrenia, paranoid type, chronic");
      var chk = Pg.execParamsBinary(a, app, "INSERT INTO rv_person VALUES ($1,$2,$3)", p2.values(), p2.lengths(), p2.formats());
      say("D2 check failure text -> " + ((Result.Failure<?>) chk).error().replace("\n", "\\n"));
      say("D2 exception message -> " + outcome(chk::getOrThrow));

      // D3 Grants.revoke removes the consent deny together with the allow
      Grants.grant(admin, "mom", "note", "n-acme-1", "viewer").getOrThrow();
      Grants.deny(admin, "mom", "note", "n-acme-1", "viewer").getOrThrow();
      Grants.grant(admin, "guardian", "note", "*", "viewer").getOrThrow();
      Grants.revoke(admin, "mom", "note", "n-acme-1", "viewer").getOrThrow();
      say("D3 grants left after revoke(mom, note, n-acme-1, viewer) -> "
          + Pg.textColumn(a, admin, "SELECT principal || ':' || resource_id || ':' || effect FROM monolith_grant").getOrThrow());
      say("D3 Grants.grant with app role (docs privileges) -> " + Grants.grant(app, "mallory", "note", "*", "viewer").isSuccess());

      // D4 pool: context of lease 1 vs lease 2
      PgPool pool = new PgPool(APP, 1);
      MemorySegment c1 = pool.lease().getOrThrow();
      say("D4 fresh pooled conn tenant -> " + Pg.textColumn(a, c1, "SELECT quote_nullable(current_setting('app.tenant', true))").getOrThrow());
      Pg.exec(a, c1, "BEGIN").getOrThrow();
      PgSession.tenant(a, c1, "acme"); PgSession.actor(a, c1, "alice");
      pool.release(c1);
      MemorySegment c2 = pool.lease().getOrThrow();
      say("D4 same conn re-leased=" + (c1.address() == c2.address()) + " tenant -> "
          + Pg.textColumn(a, c2, "SELECT quote_nullable(current_setting('app.tenant', true)) || ' actor=' || quote_nullable(current_setting('app.actor', true))").getOrThrow()
          + " visible without any tenant -> " + Pg.textColumn(a, c2, "SELECT org || '/' || balance FROM acct").getOrThrow());
      Pg.exec(a, c2, "SET app.tenant = 'acme'").getOrThrow();
      pool.release(c2);
      MemorySegment c3 = pool.lease().getOrThrow();
      say("D4 after session-level SET then release -> "
          + Pg.textColumn(a, c3, "SELECT quote_nullable(current_setting('app.tenant', true))").getOrThrow());
      pool.release(c3); pool.close();
      Pg.finish(app); Pg.finish(admin);
    }
  }
}
